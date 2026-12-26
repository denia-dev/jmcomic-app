package com.denia.jmreader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.SharedPreferences
import android.util.Base64
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit

// MARK: - 紳士漫畫 (wnacg) second source
//
// Android port of the iOS Wnacg.swift (build 98-100). HTML-scraping source
// living inside the home tab behind the JM/紳士 source switch; layout
// mirrors the Android JM side (3-col grid, 12dp margins, 10/12 spacing,
// detail follows DetailScreen's structure, reader is the black
// vertical-scroll surface with tap-to-toggle chrome).
//
// Parsing (verified 2026-12-13, same as iOS):
//   list   GET /albums-index-page-{N}.html
//   search GET /search/?q={keyword}  (pagination via &p={N}, best effort)
//   item   <li class="cate-N"><a class="ImgA" href="/photos-index-aid-{aid}.html">
//          <img src="//t4.qy0.ru/data/t/...webp"/></a><a class="txtA">标题</a>
//          <span class="info">144張圖片，創建於2026-12-13</span></li>
//   cate   GET /albums-index-cate-{id}[-page-{N}].html (same list markup)
//   tag    GET /albums-index-tag-{encoded}[-page-{N}].html (same markup)
//   detail GET /photos-index-aid-{aid}.html: category link
//          (/albums-index-cate-{id}.html "同人誌／漢化"), uploader
//          (/albums-user-uid-{uid}.html), tags
//          (<a class="dv-tag" href="/albums-index-tag-{encoded}.html">name</a>),
//          intro (<div class="dv-desc-text">, "暫無簡介" when empty)
//   pages  GET /photos-item-aid-{aid}.html (Referer slide page) returns JS
//          mReader.initData({"page_url":["http://img5.qy0.ru/.../001.webp?verify=..."]})
//          verify signatures expire, so page URLs are fetched on reader open.

// MARK: models

data class WnacgComic(
    val aid: String,
    val title: String,
    val cover: String,        // https URL string
    val pages: Int,
    val date: String,
)

data class WnacgHistoryEntry(
    val aid: String,
    val title: String,
    val cover: String,
    val pages: Int,
    val page: Int,            // last read page, 1-based
    val time: Long,
) {
    val comic: WnacgComic get() = WnacgComic(aid, title, cover, pages, "")
}

data class WnacgCategory(val cateId: Int?, val name: String) // null = latest (全部)

data class WnacgTag(val name: String, val path: String) // /albums-index-tag-{encoded}.html

data class WnacgReply(
    val cid: String,
    val name: String,
    val replyTo: String,
    val text: String,
    val time: String,
    val up: Int,
)

data class WnacgComment(
    val cid: String,
    val name: String,
    val avatar: String,
    val text: String,
    val time: String,
    val up: Int,
    val down: Int,
    val replies: List<WnacgReply> = emptyList(),
)

class WnacgDetailInfo {
    var categoryId: Int? = null
    var categoryName: String = ""
    var uploader: String = ""
    var uploaderId: String = ""
    var pages: Int = 0
    var favourites: Int = 0
    var tags: List<WnacgTag> = emptyList()
    var intro: String = ""
    var related: List<WnacgComic> = emptyList()
    var similar: List<WnacgComic> = emptyList()
}

// MARK: local store (favourites + history)

object WnacgStore {
    private var prefs: SharedPreferences? = null
    // Bumped on every mutation so composed lists re-read the store.
    var revision by mutableIntStateOf(0)
        private set

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.getSharedPreferences("wnacg.store", Context.MODE_PRIVATE)
    }

    private fun readPageKeys(prefKey: String): List<String>? {
        val raw = prefs?.getString(prefKey, null) ?: return null
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return null
        if (arr.length() != 3) return null
        return (0 until 3).map { arr.optString(it) }
            .takeIf { list -> list.all { it.length in 3..64 } }
    }

    fun pageKeys(): List<String>? = readPageKeys("pageKeys")

    /** Previous verified generation, kept so a bad rotation can fall
     *  back instead of leaving the reader with only broken keys. */
    fun previousPageKeys(): List<String>? = readPageKeys("pageKeysPrev")

    fun savePageKeys(keys: List<String>) {
        val p = prefs ?: return
        val current = pageKeys()
        if (current == keys) return
        val edit = p.edit()
        if (current != null) {
            edit.putString("pageKeysPrev", JSONArray(current).toString())
        }
        edit.putString("pageKeys", JSONArray(keys).toString()).apply()
    }

    private fun comicJson(c: WnacgComic): JSONObject = JSONObject()
        .put("aid", c.aid).put("title", c.title).put("cover", c.cover)
        .put("pages", c.pages).put("date", c.date)

    private fun comicFrom(o: JSONObject): WnacgComic = WnacgComic(
        o.optString("aid"), o.optString("title"), o.optString("cover"),
        o.optInt("pages"), o.optString("date"))

    fun favourites(): List<WnacgComic> {
        val raw = prefs?.getString("favourites", null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::comicFrom) }
    }

    fun isFavourite(aid: String): Boolean = favourites().any { it.aid == aid }

    /** Returns the new favourite state. */
    fun toggleFavourite(comic: WnacgComic): Boolean {
        val list = favourites().toMutableList()
        val idx = list.indexOfFirst { it.aid == comic.aid }
        val nowFav: Boolean
        if (idx >= 0) { list.removeAt(idx); nowFav = false }
        else { list.add(0, comic); nowFav = true }
        val arr = JSONArray()
        list.forEach { arr.put(comicJson(it)) }
        prefs?.edit()?.putString("favourites", arr.toString())?.apply()
        revision++
        return nowFav
    }

    fun history(): List<WnacgHistoryEntry> {
        val raw = prefs?.getString("history", null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o ->
                WnacgHistoryEntry(o.optString("aid"), o.optString("title"),
                    o.optString("cover"), o.optInt("pages"),
                    o.optInt("page", 1), o.optLong("time"))
            }
        }.sortedByDescending { it.time }
    }

    fun record(comic: WnacgComic, page: Int) {
        val list = history().filter { it.aid != comic.aid }.toMutableList()
        list.add(0, WnacgHistoryEntry(comic.aid, comic.title, comic.cover,
            comic.pages, maxOf(1, page), System.currentTimeMillis()))
        val arr = JSONArray()
        list.take(200).forEach { e ->
            arr.put(JSONObject().put("aid", e.aid).put("title", e.title)
                .put("cover", e.cover).put("pages", e.pages)
                .put("page", e.page).put("time", e.time))
        }
        prefs?.edit()?.putString("history", arr.toString())?.apply()
        revision++
    }

    /** Downloaded/online shared progress entry point. */
    fun recordProgress(comic: WnacgComic, page: Int) = record(comic, page)

    fun lastPage(aid: String): Int? = history().firstOrNull { it.aid == aid }?.page
}

// MARK: client (HTML scraping)

object WnacgClient {
    private val MIRRORS = listOf(
        "https://www.wnacg.com",
        "https://www.wnacg.org",
        "https://www.wnacg.ru",
        "https://www.wn01.cc",
        "https://www.wn02.cc",
    )
    @Volatile private var activeBase: String = MIRRORS.first()
    private val builtinKeys = listOf("wnacg.com", "rM9#kL2\$vP7!qX4", "wN5@cG8^tB3&zH6")
    @Volatile private var cachedKeys: List<String>? = null
    @Volatile private var keysFetchedAt: Long = 0
    private const val UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15"

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    fun currentBase(): String = activeBase

    private fun orderedMirrors(): List<String> {
        val cur = activeBase
        return listOf(cur) + MIRRORS.filter { it != cur }
    }

    private suspend fun fetchOnce(url: String, referer: String? = null,
                                  callTimeoutSec: Long = 0): String =
        withContext(Dispatchers.IO) {
            val b = Request.Builder().url(url).header("User-Agent", UA)
            if (referer != null) b.header("Referer", referer)
            (if (callTimeoutSec > 0) client.newBuilder()
                .callTimeout(callTimeoutSec, TimeUnit.SECONDS).build()
             else client).newCall(b.build()).execute().use { resp ->
                if (!resp.isSuccessful) throw Exception("请求失败 ${resp.code}")
                resp.body?.string() ?: ""
            }
        }

    /** Try the active mirror first, then fall back across [MIRRORS] with
     *  short timeouts and optional validation (e.g. rejecting WAF/empty HTML). */
    private suspend fun fetchPath(
        path: String,
        refererPath: String? = null,
        callTimeoutSec: Long = 10,
        attemptsPerMirror: Int = 1,
        validate: ((String) -> Boolean)? = null,
    ): String {
        val normPath = if (path.startsWith("/")) path else "/$path"
        var lastError: Throwable? = null
        for (base in orderedMirrors()) {
            val url = base + normPath
            val ref = refererPath?.let { base + (if (it.startsWith("/")) it else "/$it") }
            for (attempt in 1..attemptsPerMirror) {
                try {
                    val body = fetchOnce(url, referer = ref, callTimeoutSec = callTimeoutSec)
                    if (validate != null && !validate(body)) {
                        throw Exception("镜像返回异常页面")
                    }
                    activeBase = base
                    return body
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    lastError = e
                    if (attempt < attemptsPerMirror) delay(250L * attempt)
                }
            }
        }
        throw (lastError ?: Exception("紳士源请求失败"))
    }

    suspend fun latest(page: Int): List<WnacgComic> =
        parseList(fetchPath("/albums-index-page-$page.html"))

    suspend fun ranking(page: Int): List<WnacgComic> {
        val suffix = if (page > 1) "-page-$page" else ""
        return parseList(fetchPath("/albums-favorite_ranking$suffix.html"))
    }

    suspend fun category(cateId: Int, page: Int): List<WnacgComic> {
        val suffix = if (page > 1) "-page-$page" else ""
        return parseList(fetchPath("/albums-index-cate-$cateId$suffix.html"))
    }

    suspend fun tag(path: String, page: Int): List<WnacgComic> {
        var p = path
        if (page > 1 && p.endsWith(".html")) p = p.dropLast(5) + "-page-$page.html"
        return parseList(fetchPath(p))
    }

    suspend fun search(keyword: String, page: Int): List<WnacgComic> {
        // ID search: detail pages show/copy "wnacg{aid}", but the site
        // search matches titles only, so resolve an ID straight to its
        // album instead of sending it to /search/.
        idSearchAid(keyword)?.let { aid ->
            if (page > 1) return emptyList()
            val html = fetchPath("/photos-index-aid-$aid.html", callTimeoutSec = 10)
            return parseDetailComic(html, aid)?.let { listOf(it) } ?: emptyList()
        }
        val q = URLEncoder.encode(keyword, "UTF-8")
        var path = "/search/?q=$q"
        if (page > 1) path += "&p=$page"
        return parseList(fetchPath(path, callTimeoutSec = 10))
    }

    suspend fun detail(aid: String): WnacgDetailInfo =
        parseDetail(fetchPath("/photos-index-aid-$aid.html"))

    /** Read-only comments, 10 per page. sort: "hot" or "new". */
    suspend fun comments(aid: String, sort: String, page: Int): List<WnacgComment> =
        parseComments(fetchPath(
            "/?ctl=comment&act=frag&aid=$aid&sort=$sort&page=$page",
            refererPath = "/photos-index-aid-$aid.html",
            callTimeoutSec = 15,
            validate = { it.contains("plItem") || it.contains("plEmpty") },
        ))

    /** Uploader works list; pagination is cursor-based on the site
     *  (/albums-user-uid-{uid}-cursor-{lastAid}.html). */
    suspend fun uploaderWorks(uid: String, cursor: String? = null): List<WnacgComic> {
        val suffix = if (cursor.isNullOrEmpty()) "" else "-cursor-$cursor"
        return parseUserList(fetchPath("/albums-user-uid-$uid$suffix.html"))
    }

    /** mReader.initData({...}): page_url holds only the first pages in
     *  plain text; the rest arrive as p_enc [hostIndex, base64] entries
     *  keyed to the site host (domain-bound anti-mirror scheme). The key
     *  domain is pinned to wnacg.com regardless of the mirror fetched
     *  from. Old-format payloads carry only page_url and are taken as-is. */
    /** h_sig did not match these keys: they are the wrong generation,
     *  so the caller should refresh keys immediately instead of
     *  retrying mirrors with the same set. */
    class PageKeyMismatchException : Exception("页图解析失败")

    fun parsePageUrls(html: String, keys: List<String> = builtinKeys,
                      expectedPages: Int = 0): List<String> {
        val obj = extractInitData(html) ?: throw Exception("页图解析失败")
        val plainArr = obj.optJSONArray("page_url")
        val plain = if (plainArr == null) emptyList() else
            (0 until plainArr.length()).map { i ->
                plainArr.opt(i) as? String ?: throw Exception("页图解析失败")
            }
        val urls = plain.map { httpsify(it) }.toMutableList()
        if (urls.any { it.isBlank() }) throw Exception("页图解析失败")
        val enc = obj.optJSONArray("p_enc")
        if (enc != null && enc.length() > 0) {
            val hostsArr = obj.optJSONArray("h_map")
            val hosts = if (hostsArr == null) emptyList() else
                (0 until hostsArr.length()).map { i ->
                    hostsArr.opt(i) as? String ?: throw Exception("页图解析失败")
                }
            val sig = obj.optString("h_sig")
            if (keys.size != 3) throw Exception("页图解析失败")
            val expected = fnv32("${keys[0]}|${keys[2]}")
                .toString(16).padStart(8, '0')
            if (expected != sig.lowercase()) throw PageKeyMismatchException()
            val k1 = fnv32("${keys[0]}|${keys[1]}")
            for (j in 0 until enc.length()) {
                val pair = enc.optJSONArray(j) ?: throw Exception("页图解析失败")
                if (pair.length() < 2) throw Exception("页图解析失败")
                val hIdx = (pair.opt(0) as? Number)?.toInt()
                    ?: throw Exception("页图解析失败")
                if (hIdx !in hosts.indices) throw Exception("页图解析失败")
                val b64 = pair.opt(1) as? String ?: throw Exception("页图解析失败")
                val path = decodePath(b64, k1, plain.size + j)
                    ?: throw Exception("页图解析失败")
                // A wrong key set can occasionally decode to valid UTF-8
                // garbage; real page paths are absolute and spaceless.
                if (!path.startsWith("/") || path.any { it.isWhitespace() || it.isISOControl() }) {
                    throw Exception("页图解析失败")
                }
                val url = httpsify(hosts[hIdx] + path)
                if (url.isBlank()) throw Exception("页图解析失败")
                urls.add(url)
            }
        }
        val sizes = obj.optJSONArray("page_size")
        if (sizes != null && sizes.length() > 0 && sizes.length() != urls.size) {
            throw Exception("页图解析失败")
        }
        if (urls.isEmpty()) throw Exception("页图解析失败")
        // Total-page check from the caller: page_size is not always
        // present, and a truncated payload must not silently open as a
        // short book. Extra pages are tolerated (list metadata can lag
        // behind the album), missing pages are not.
        if (expectedPages > 0 && urls.size < expectedPages) {
            throw Exception("页图解析失败")
        }
        return urls
    }

    private fun httpsify(s: String): String {
        val t = s.replace("\\/", "/")
        return if (t.startsWith("http://")) "https://" + t.substring(7) else t
    }

    private fun fnv32(s: String): UInt {
        var h = 2166136261u
        for (c in s) h = (h xor c.code.toUInt()) * 16777619u
        return h
    }

    private fun decodePath(b64: String, k1: UInt, idx: Int): String? {
        var t = b64
        while (t.length % 4 != 0) t += "="
        val data = try {
            Base64.decode(t, Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            return null
        }
        var x = k1 xor (idx.toUInt() * 2654435761u)
        if (x == 0u) x = 0x9E3779B9u
        val out = ByteArray(data.size)
        for (i in data.indices) {
            x = x xor (x shl 13)
            x = x xor (x shr 17)
            x = x xor (x shl 5)
            out[i] = (data[i].toInt() xor (x and 0xFFu).toInt()).toByte()
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out)).toString()
        } catch (e: Exception) {
            null
        }
    }

    /** Balanced-brace extraction of the mReader.initData({...}) object. */
    private fun extractInitData(html: String): JSONObject? {
        val marker = html.indexOf("mReader.initData(")
        if (marker < 0) return null
        val rest = html.substring(marker + "mReader.initData(".length)
        val open = rest.indexOf('{')
        if (open < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in open until rest.length) {
            val ch = rest[i]
            if (inString) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inString = false
            } else if (ch == '"') {
                inString = true
            } else if (ch == '{') {
                depth++
            } else if (ch == '}') {
                depth--
                if (depth == 0) {
                    return try {
                        JSONObject(rest.substring(open, i + 1))
                    } catch (e: Exception) {
                        null
                    }
                }
            }
        }
        return null
    }

    private fun validKeys(arr: JSONArray?): List<String>? {
        if (arr == null || arr.length() != 3) return null
        val keys = (0 until 3).map { arr.optString(it) }
        return keys.takeIf { list ->
            list.all { it.length in 3..64 && it.none { c -> c.isWhitespace() || c == '/' } }
        }
    }

    private fun storedKeys(): List<String> =
        cachedKeys ?: WnacgStore.pageKeys()?.also { cachedKeys = it } ?: builtinKeys

    /** Fetch a candidate key set. Candidates are NOT cached or
     *  persisted here: a shape-valid but wrong set must not overwrite
     *  the last verified generation. Promotion happens in
     *  [promoteKeys] after a payload actually decrypts with them. */
    private suspend fun fetchKeys(): List<String>? {
        keysFetchedAt = System.currentTimeMillis()
        val stamp = System.currentTimeMillis() / 1000
        val body = try {
            fetchOnce(
                "https://my-modules.peimingliang8.workers.dev/jm/domains.json?t=$stamp",
                callTimeoutSec = 4,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        return validKeys(runCatching { JSONObject(body).optJSONArray("w") }.getOrNull())
    }

    /** A key set that just decrypted a real payload becomes the stored
     *  generation (the one it replaces is kept as the previous one). */
    private fun promoteKeys(keys: List<String>) {
        cachedKeys = keys
        WnacgStore.savePageKeys(keys)
    }

    private suspend fun currentKeys(): List<String> {
        if (System.currentTimeMillis() - keysFetchedAt < 300_000) return storedKeys()
        return fetchKeys() ?: storedKeys()
    }

    suspend fun pageUrls(aid: String, expectedPages: Int = 0): List<String> {
        val html = fetchPath(
            path = "/photos-item-aid-$aid.html",
            refererPath = "/photos-slide-aid-$aid.html",
            callTimeoutSec = 10,
            attemptsPerMirror = 2,
            // Mirror fallback is for transport/WAF failures; key
            // generations are tried against this payload below, so a
            // signature mismatch no longer burns every mirror first.
            validate = { it.contains("mReader.initData(") },
        )
        // Try generations newest-first: fresh candidate, stored,
        // previous, built-in. Only a set that decrypts this payload
        // gets promoted/persisted.
        val generations = mutableListOf<List<String>>()
        fun addGeneration(keys: List<String>?) {
            if (keys != null && keys !in generations) generations.add(keys)
        }
        addGeneration(currentKeys())
        addGeneration(storedKeys())
        addGeneration(WnacgStore.previousPageKeys())
        addGeneration(builtinKeys)
        var lastError: Throwable? = null
        var sawMismatch = false
        var sawOtherFailure = false
        for (keys in generations) {
            try {
                val urls = parsePageUrls(html, keys, expectedPages)
                promoteKeys(keys)
                return urls
            } catch (e: PageKeyMismatchException) {
                sawMismatch = true
                lastError = e
            } catch (e: Exception) {
                // A generation got past the signature check (or the
                // payload itself is broken): refreshing keys will not
                // fix a truncated/malformed payload.
                sawOtherFailure = true
                lastError = e
            }
        }
        if (sawMismatch && !sawOtherFailure) {
            // Wrong generation: refresh immediately (bypassing the
            // 5-minute throttle) and retry against the same payload.
            val fresh = fetchKeys()
            if (fresh != null && fresh !in generations) {
                val urls = parsePageUrls(html, fresh, expectedPages)
                promoteKeys(fresh)
                return urls
            }
        }
        throw (lastError ?: Exception("页图解析失败"))
    }

    /** Fetch raw page image bytes without decoding, so download pipelines can
     *  run network fetches at higher concurrency than bitmap decoding. */
    suspend fun fetchPageBytes(url: String): ByteArray = withContext(Dispatchers.IO) {
        var lastError: Throwable? = null
        for (attempt in 1..2) {
            try {
                val req = Request.Builder().url(url)
                    .header("User-Agent", UA)
                    .header("Referer", "$activeBase/")
                    .build()
                return@withContext client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw Exception("请求失败 ${resp.code}")
                    resp.body?.bytes() ?: throw Exception("空响应")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                if (attempt < 2) delay(250L)
            }
        }
        throw (lastError ?: Exception("图片加载失败"))
    }

    /** Decode raw 紳士 page bytes (plain webp/jpeg, no JM scrambling) 1:1. */
    fun decodePageBitmap(bytes: ByteArray): Bitmap {
        val opts = BitmapFactory.Options().apply { inScaled = false }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: throw Exception("图片解码失败")
    }

    /** Fetch one page image as a bitmap for the download pipeline.
     *  紳士 pages are plain webp/jpeg (no JM scrambling), decoded as-is. */
    suspend fun fetchPageBitmap(url: String): Bitmap =
        decodePageBitmap(fetchPageBytes(url))

    /** "wnacg123456" (the ID shown/copied on detail pages) -> "123456". */
    fun idSearchAid(keyword: String): String? {
        val kw = keyword.trim().lowercase()
        if (!kw.startsWith("wnacg")) return null
        val digits = kw.drop(5).trim('-', '_', ' ')
        return digits.takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() } }
    }

    /** Build a comic from a detail page (for ID search). Null when the
     *  page is not that album (missing ID lands on a generic page). */
    fun parseDetailComic(html: String, aid: String): WnacgComic? {
        var title = decodeEntities(
            firstMatch("<meta property=\"og:title\" content=\"([^\"]+)\"", html)
                ?: firstMatch("<title>([^<]+)</title>", html) ?: "").trim()
        title = title.replace(Regex("\\s*[-|]\\s*紳士漫畫.*$"), "").trim()
        // Mobile template has no "wnacg{aid}" text, self link or og:
        // tags; a missing ID lands on the site-title page with no
        // cover, so validate on title + cover instead.
        if (title.isEmpty() || title.startsWith("紳士漫畫")) return null
        var cover = firstMatch("<meta property=\"og:image\" content=\"([^\"]+)\"", html)
            ?: firstMatch("<img[^>]+src=\"([^\"]*/data/t/[^\"]+)\"", html) ?: ""
        cover = cover.trimStart('/')
        if (cover.isNotEmpty() && !cover.startsWith("http")) cover = "https://$cover"
        if (cover.isEmpty()) return null
        val date = firstMatch("上傳於\\s*(\\d{4}-\\d{2}-\\d{2})", html) ?: ""
        return WnacgComic(aid, title, cover, parseDetail(html).pages, date)
    }

    fun parseList(html: String): List<WnacgComic> {
        // One <li> per album; split first so fields stay paired.
        val out = mutableListOf<WnacgComic>()
        val seen = mutableSetOf<String>()
        for (chunk in html.split("<li class=\"cate-").drop(1)) {
            val aid = firstMatch("""photos-index-aid-(\d+)\.html""", chunk) ?: continue
            if (!seen.add(aid)) continue
            var cover = firstMatch("""<img[^>]+src="([^"]+)"""", chunk) ?: ""
            if (cover.startsWith("//")) cover = "https:$cover"
            // Search results have no txtA: title is the overlay span
            // inside the ImgA cover link.
            val title = decodeEntities(
                firstMatch("""class="txtA"[^>]*>([^<]+)</a>""", chunk)
                    ?: firstMatch(
                        """class="ImgA[^>]*>[\s\S]*?<span[^>]*>([^<]+)</span>""",
                        chunk)
                    ?: "").trim()
            val info = firstMatch("""class="info">([^<]+)""", chunk) ?: ""
            val pages = firstMatch("""(\d+)\s*[張张][圖图]片""", info)?.toIntOrNull() ?: 0
            val date = firstMatch("""(\d{4}-\d{2}-\d{2})""", info) ?: ""
            if (title.isEmpty()) continue
            out.add(WnacgComic(aid, title, cover, pages, date))
        }
        if (out.isNotEmpty()) return out
        // Ranking page uses a different mobile template: itemBox blocks
        // with a.title, itemImg cover, 共N張 and a date.
        for (chunk in html.split("class=\"itemBox\"").drop(1)) {
            val aid = firstMatch("""photos-index-aid-(\d+)\.html""", chunk) ?: continue
            if (!seen.add(aid)) continue
            val title = decodeEntities(
                firstMatch("""class="title"[^>]*>([^<]+)</a>""", chunk) ?: "").trim()
            if (title.isEmpty()) continue
            var cover = firstMatch("""<img[^>]+src="([^"]+)"""", chunk) ?: ""
            if (cover.startsWith("//")) cover = "https:$cover"
            val pages = firstMatch("""共(\d+)\s*[張张]""", chunk)?.toIntOrNull() ?: 0
            val date = firstMatch("""(\d{4}-\d{2}-\d{2})""", chunk) ?: ""
            out.add(WnacgComic(aid, title, cover, pages, date))
        }
        return out
    }

    fun parseDetail(html: String): WnacgDetailInfo {
        val info = WnacgDetailInfo()
        // Category: <a class="pd" href="/albums-index-cate-1.html">同人誌／漢化</a>
        // (the iconRet back link to the same URL has no text, so require text)
        Regex("""href="/albums-index-cate-(\d+)\.html">([^<]+)</a>""").find(html)?.let { m ->
            info.categoryId = m.groupValues[1].toIntOrNull()
            info.categoryName = decodeEntities(m.groupValues[2]).trim()
        }
        Regex("""href="/albums-user-uid-(\d+)\.html">([^<]+)</a>""").find(html)?.let { m ->
            info.uploaderId = m.groupValues[1]
            info.uploader = decodeEntities(m.groupValues[2]).trim()
        }
        // Pages + favourite count: <span class="date">201P · 收藏 281</span>
        firstMatch("""class="date">([^<]+)</span>""", html)?.let { meta ->
            info.pages = firstMatch("""(\d+)\s*P""", meta)?.toIntOrNull() ?: 0
            info.favourites = firstMatch("""收藏\s*(\d+)""", meta)?.toIntOrNull() ?: 0
        }
        // Tags: <a class="dv-tag" href="/albums-index-tag-{encoded}.html">name</a>
        info.tags = Regex("""class="dv-tag"[^>]*href="(/albums-index-tag-[^"]+\.html)">([^<]+)</a>""")
            .findAll(html)
            .map { WnacgTag(decodeEntities(it.groupValues[2]).trim(), it.groupValues[1]) }
            .filter { it.name.isNotEmpty() }
            .toList()
        // Intro: <div class="dv-desc-text" ...> ... </div> ("暫無簡介" = empty)
        firstMatch("""class="dv-desc-text"[^>]*>([\s\S]*?)</div>""", html)?.let { raw ->
            val text = stripTags(raw).trim()
            if (!text.contains("暫無簡介")) info.intro = text
        }
        // Related blocks: dv-rec-item anchors under two section headings.
        for (section in html.split("dv-section-hd").drop(1)) {
            val items = parseRelated(section)
            if (items.isEmpty()) continue
            if (section.contains("看過這本的人也看了")) info.related = items
            else if (section.contains("相似標籤推薦")) info.similar = items
        }
        return info
    }

    private fun parseRelated(html: String): List<WnacgComic> =
        Regex("""class="dv-rec-item" href="/photos-index-aid-(\d+)\.html">[\s\S]*?<img src="([^"]+)"[^>]*>[\s\S]*?class="dv-rec-title">([^<]+)</p>""")
            .findAll(html).map { m ->
                var cover = m.groupValues[2]
                if (cover.startsWith("//")) cover = "https:$cover"
                WnacgComic(m.groupValues[1],
                    decodeEntities(m.groupValues[3]).trim(), cover, 0, "")
            }.filter { it.title.isNotEmpty() }.toList()

    fun parseComments(html: String): List<WnacgComment> {
        if (!html.contains("plItem") && html.contains("plEmpty")) return emptyList()
        val out = mutableListOf<WnacgComment>()
        for (chunk in html.split("class=\"plItem\"").drop(1)) {
            val cid = firstMatch("""data-id="(\d+)"""", chunk) ?: continue
            var avatar = firstMatch("""class="plAv" src="([^"]+)"""", chunk) ?: ""
            if (avatar.startsWith("//")) avatar = "https:$avatar"
            else if (avatar.isNotEmpty() && !avatar.startsWith("http")) {
                avatar = "https://www.wnacg.com/" + avatar.trim('/')
            }
            val name = stripTags(
                firstMatch("""class="plName">([\s\S]*?)</div>""", chunk) ?: "").trim()
            val text = stripTags(
                firstMatch("""class="plText">([\s\S]*?)</div>""", chunk) ?: "").trim()
            if (name.isEmpty() && text.isEmpty()) continue
            val time = stripTags(
                firstMatch("""class="plTime">([^<]+)</span>""", chunk) ?: "").trim()
            val up = firstMatch("""class="plUp"[\s\S]*?<i>(\d+)</i>""", chunk)
                ?.toIntOrNull() ?: 0
            val down = firstMatch("""class="plDown"[\s\S]*?<i>(\d+)</i>""", chunk)
                ?.toIntOrNull() ?: 0
            // Hot replies only; plReFull repeats them, so stop before it.
            val replies = mutableListOf<WnacgReply>()
            val hot = chunk.split("plReHot").drop(1).firstOrNull()
            if (hot != null) {
                val scope = hot.split("plReFull").first()
                for (r in scope.split("class=\"plRe\"").drop(1)) {
                    val rid = firstMatch("""data-id="(\d+)"""", r) ?: continue
                    val rName = stripTags(
                        firstMatch("""class="plName">([\s\S]*?)</span>""", r) ?: "").trim()
                    val replyTo = stripTags(
                        firstMatch("""@([^<]+)</em>""", r) ?: "").trim()
                    var rText = r
                    val metaIdx = rText.indexOf("class=\"plMeta\"")
                    if (metaIdx >= 0) rText = rText.substring(0, metaIdx)
                    rText = stripTags(rText).trim()
                    // Strip leading "name 回覆 @x：" prefix.
                    val colonIdx = rText.indexOf('：')
                    if (colonIdx >= 0) rText = rText.substring(colonIdx + 1).trim()
                    if (rName.isEmpty() && rText.isEmpty()) continue
                    val rTime = stripTags(
                        firstMatch("""class="plTime">([^<]+)</span>""", r) ?: "").trim()
                    val rUp = firstMatch("""class="plUp"[\s\S]*?<i>(\d+)</i>""", r)
                        ?.toIntOrNull() ?: 0
                    replies.add(WnacgReply(rid, rName, replyTo, rText, rTime, rUp))
                }
            }
            out.add(WnacgComment(cid, name, avatar, text, time, up, down, replies))
        }
        return out
    }

    fun parseUserList(html: String): List<WnacgComic> {
        // The app's iPhone UA gets the mobile template, whose user page
        // uses the same cate- list markup as the main list; gallary_item
        // blocks only appear in the desktop template.
        if (!html.contains("gallary_item")) return parseList(html)
        val out = mutableListOf<WnacgComic>()
        val seen = mutableSetOf<String>()
        for (chunk in html.split("gallary_item").drop(1)) {
            val aid = firstMatch("""photos-index-aid-(\d+)\.html""", chunk) ?: continue
            if (!seen.add(aid)) continue
            val title = decodeEntities(
                firstMatch("""class="title">[\s\S]*?title="([^"]+)"""", chunk) ?: "").trim()
            if (title.isEmpty()) continue
            var cover = firstMatch("""<img[^>]+src="([^"]+)"""", chunk) ?: ""
            if (cover.startsWith("//")) cover = "https:$cover"
            val pages = firstMatch("""(\d+)\s*[張张][圖图]片""", chunk)?.toIntOrNull() ?: 0
            val date = firstMatch("""(\d{4}-\d{2}-\d{2})""", chunk) ?: ""
            out.add(WnacgComic(aid, title, cover, pages, date))
        }
        return out
    }

    private fun firstMatch(pattern: String, text: String): String? =
        Regex(pattern).find(text)?.groupValues?.getOrNull(1)

    private fun stripTags(html: String): String {
        val s = html.replace("<br />", "\n").replace("<br/>", "\n").replace("<br>", "\n")
        return decodeEntities(Regex("<[^>]+>").replace(s, ""))
    }

    private fun decodeEntities(s: String): String = s
        .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
}

// MARK: image loading (Referer header; Coil memory/disk cache)

@Composable
private fun wnacgImageRequest(url: String, retryTick: Int = 0): ImageRequest {
    val context = LocalContext.current
    return remember(url, retryTick) {
        ImageRequest.Builder(context)
            .data(url)
            .apply {
                if (retryTick > 0) {
                    memoryCachePolicy(CachePolicy.DISABLED)
                    diskCachePolicy(CachePolicy.DISABLED)
                }
            }
            .addHeader("Referer", "${WnacgClient.currentBase()}/")
            .addHeader("User-Agent",
                "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15")
            .crossfade(true)
            .build()
    }
}

/** Fixed 3:4 cover slot (same metrics as the JM CoverImage). */
@Composable
fun WnacgCover(url: String, modifier: Modifier = Modifier) {
    Box(modifier.aspectRatio(3f / 4f).clip(RoundedCornerShape(10.dp))
        .background(MaterialTheme.colorScheme.surfaceVariant)) {
        if (url.isNotEmpty()) {
            AsyncImage(model = wnacgImageRequest(url), contentDescription = null,
                contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

// MARK: home (search + favourites/history + categories + latest)

/** Home tab state hoisted into a singleton so returning from a detail /
 *  list page keeps the chosen category (and search text / shuffle page)
 *  instead of resetting to 全部. */
object WnacgHomeState {
    var searchText by mutableStateOf("")
    var selected by mutableIntStateOf(0)
    var startPage by mutableIntStateOf(1)
    var shuffleSeed by mutableIntStateOf(0)
}

@Composable
fun WnacgHomeScreen(router: Router) {
    // Verified cate ids (2026-12-13). The 6/9/13/17 and 7/10/14/18 groups
    // repeat these names under other sections; left out to avoid confusion.
    val categories = remember {
        listOf(
            WnacgCategory(null, "全部"),
            WnacgCategory(-1, "排行榜"),
            WnacgCategory(1, "漢化"),
            WnacgCategory(12, "日語"),
            WnacgCategory(16, "English"),
            WnacgCategory(2, "CG畫集"),
            WnacgCategory(3, "Cosplay"),
            WnacgCategory(22, "3D漫畫"),
            WnacgCategory(37, "AI圖集"),
        )
    }
    val cate = categories[WnacgHomeState.selected.coerceIn(categories.indices)]

    Column(Modifier.fillMaxSize()) {
        // Search capsule (same shape as the JM home header search).
        OutlinedTextField(
            value = WnacgHomeState.searchText,
            onValueChange = { WnacgHomeState.searchText = it },
            placeholder = { Text("搜索紳士漫畫") },
            singleLine = true,
            shape = RoundedCornerShape(50),
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                focusedContainerColor = MaterialTheme.colorScheme.surface,
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                focusedBorderColor = Pink,
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                val kw = WnacgHomeState.searchText.trim()
                if (kw.isNotEmpty()) router.push(WnacgListDest(kw, "search", kw))
            }),
            leadingIcon = {
                Icon(Icons.Default.Search, contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(17.dp))
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        )
        // Favourites / history entries at the top (iOS placement).
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surface,
                border = androidx.compose.foundation.BorderStroke(
                    1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.weight(1f).clickable { router.push(WnacgFavouritesDest) }) {
                Row(Modifier.padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Favorite, contentDescription = null,
                        tint = Pink, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("我的收藏", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Pink)
                }
            }
            Surface(shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surface,
                border = androidx.compose.foundation.BorderStroke(
                    1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.weight(1f).clickable { router.push(WnacgHistoryDest) }) {
                Row(Modifier.padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.History, contentDescription = null,
                        tint = Pink, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("观看历史", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Pink)
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        // Category chips, horizontally scrollable, pink selected state.
        Row(verticalAlignment = Alignment.CenterVertically) {
        LazyRow(contentPadding = PaddingValues(start = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f)) {
            items(categories.indices.toList()) { i ->
                val sel = i == WnacgHomeState.selected
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (sel) Pink else MaterialTheme.colorScheme.surface,
                    border = if (sel) null else androidx.compose.foundation.BorderStroke(
                        1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.clickable {
                        WnacgHomeState.selected = i; WnacgHomeState.startPage = 1
                    },
                ) {
                    Text(categories[i].name, fontSize = 13.sp,
                        fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (sel) Color.White else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp))
                }
            }
        }
        Surface(shape = RoundedCornerShape(50), color = Pink.copy(alpha = 0.12f),
            modifier = Modifier.padding(end = 12.dp).clickable {
                WnacgHomeState.startPage = (2..200).random()
                WnacgHomeState.shuffleSeed++
            }) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Refresh, contentDescription = "换一批",
                    tint = Pink, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("换一批", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Pink)
            }
        }
        }
        WnacgPagedGrid(
            loader = { page ->
                when {
                    cate.cateId == -1 -> WnacgClient.ranking(page)
                    cate.cateId != null -> WnacgClient.category(cate.cateId, page)
                    else -> WnacgClient.latest(page)
                }
            },
            router = router,
            key = "wnacg-home-${cate.cateId ?: "all"}-" +
                "${WnacgHomeState.startPage}-${WnacgHomeState.shuffleSeed}",
            startPage = WnacgHomeState.startPage,
        )
    }
}

// MARK: paged grid (category / tag / search / home share this)

@Composable
fun WnacgPagedGrid(loader: suspend (Int) -> List<WnacgComic>, router: Router, key: Any,
                   startPage: Int = 1,
                   loadingText: String = "加载中…",
                   emptyText: String = "没有找到相关漫画",
                   failText: String = "加载失败，点击重试") {
    var items by remember(key) { mutableStateOf<List<WnacgComic>>(emptyList()) }
    var page by remember(key) { mutableIntStateOf(startPage - 1) }
    var loading by remember(key) { mutableStateOf(false) }
    var ended by remember(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    // Grid state is per-key too: reusing the previous category's scroll
    // position/layout made the load-more trigger read stale state.
    val gridState = key(key) { rememberLazyGridState() }
    val scope = rememberCoroutineScope()
    // loadNext runs in a scope that outlives recompositions, so read the
    // loader/key through updated-state holders instead of capturing the
    // values from whichever composition launched it.
    val currentLoader by rememberUpdatedState(loader)
    val currentKey by rememberUpdatedState(key)

    suspend fun loadNext() {
        if (loading || ended) return
        val myKey = key
        loading = true
        error = null
        try {
            while (true) {
                val target = page + 1
                val next = try {
                    currentLoader(target)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 换一批跳到不存在的页码：退到更小页码重试。
                    if (items.isEmpty() && target > 1 && currentKey == myKey) {
                        page = maxOf(1, target / 2) - 1
                        continue
                    }
                    if (currentKey == myKey) error = e.message ?: "加载失败"
                    return
                }
                // Category switched mid-flight: drop the stale page
                // instead of appending it to the new list.
                if (currentKey != myKey) return
                val known = items.mapTo(HashSet()) { it.aid }
                val fresh = next.filter { it.aid !in known }
                if (fresh.isEmpty()) {
                    if (items.isEmpty() && target > 1) {
                        page = maxOf(1, target / 2) - 1
                        continue
                    }
                    ended = true
                }
                items = items + fresh
                page = target
                return
            }
        } finally {
            if (currentKey == myKey) loading = false
        }
    }
    LaunchedEffect(key) { if (items.isEmpty()) scope.launch { loadNext() } }
    val shouldLoadMore by remember(key, gridState) {
        derivedStateOf {
            val info = gridState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            !ended && !loading && items.isNotEmpty() && last >= items.size - 6
        }
    }
    // Launch into the composition scope, NOT this effect: loadNext flips
    // `loading`, which flips shouldLoadMore back to false and would
    // cancel the effect (and the in-flight page load) immediately.
    LaunchedEffect(shouldLoadMore) { if (shouldLoadMore) scope.launch { loadNext() } }

    when {
        loading && items.isEmpty() -> Box(Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Pink)
                Spacer(Modifier.height(12.dp))
                Text(loadingText, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        error != null && items.isEmpty() -> Box(Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center) {
            Text(failText, color = Pink, fontWeight = FontWeight.Medium,
                modifier = Modifier.clickable { scope.launch { loadNext() } }
                    .padding(16.dp))
        }
        items.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(emptyText, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        else -> LazyVerticalGrid(GridCells.Fixed(3), state = gridState,
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(items, key = { it.aid }) { WnacgCell(it, router) }
            if (loading) item(span = { GridItemSpan(3) }) {
                Box(Modifier.fillMaxWidth().padding(12.dp),
                    contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Pink)
                }
            }
        }
    }
}

@Composable
fun WnacgCell(comic: WnacgComic, router: Router) {
    Column(Modifier.clickable { router.push(WnacgDetailDest(comic)) }) {
        WnacgCover(comic.cover, Modifier.fillMaxWidth())
        Text(comic.title, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis,
            fontSize = 12.sp, lineHeight = 15.sp, modifier = Modifier.padding(top = 4.dp))
        Text(if (comic.pages > 0) "${comic.pages} 页" else " ",
            maxLines = 1, fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Category / tag / search list page (kind: "cate" | "tag" | "search"). */
@Composable
fun WnacgListScreen(dest: WnacgListDest, router: Router) {
    Column(Modifier.fillMaxSize()) {
        TopBar(title = dest.title) { router.pop() }
        WnacgPagedGrid(
            loader = { page ->
                when (dest.kind) {
                    "cate" -> WnacgClient.category(dest.arg.toIntOrNull() ?: 0, page)
                    "tag" -> WnacgClient.tag(dest.arg, page)
                    else -> WnacgClient.search(dest.arg, page)
                }
            },
            router = router,
            key = "wnacg-${dest.kind}-${dest.arg}",
            loadingText = if (dest.kind == "search") "搜索中…" else "加载中…",
            failText = if (dest.kind == "search") "搜索失败，点击重试"
                       else "加载失败，点击重试",
        )
    }
}

@Composable
fun WnacgFavouritesScreen(router: Router) {
    val rev = WnacgStore.revision
    val items = remember(rev) { WnacgStore.favourites() }
    Column(Modifier.fillMaxSize()) {
        TopBar(title = "我的收藏") { router.pop() }
        if (items.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("还没有收藏", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyVerticalGrid(GridCells.Fixed(3),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(items, key = { it.aid }) { WnacgCell(it, router) }
            }
        }
    }
}

@Composable
fun WnacgHistoryScreen(router: Router) {
    val rev = WnacgStore.revision
    val entries = remember(rev) { WnacgStore.history() }
    Column(Modifier.fillMaxSize()) {
        TopBar(title = "观看历史") { router.pop() }
        if (entries.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("还没有观看记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(bottom = 20.dp)) {
                items(entries, key = { it.aid }) { entry ->
                    Row(Modifier.fillMaxWidth()
                        .clickable { router.push(WnacgDetailDest(entry.comic)) }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        WnacgCover(entry.cover, Modifier.width(54.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(entry.title, fontSize = 14.sp, maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                            Text("读到第 ${entry.page} 页", fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp))
                        }
                        Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    HorizontalDivider(modifier = Modifier.padding(start = 80.dp),
                        thickness = 0.5.dp)
                }
            }
        }
    }
}

@Composable
private fun WnacgSectionHeader(title: String) {
    Row(verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(top = 6.dp)) {
        Box(Modifier.width(3.dp).height(14.dp)
            .clip(RoundedCornerShape(2.dp)).background(Pink))
        Spacer(Modifier.width(6.dp))
        Text(title, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun WnacgRelatedGrid(items: List<WnacgComic>, router: Router) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        items.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { item ->
                    Column(Modifier.weight(1f).clickable {
                        router.push(WnacgDetailDest(item))
                    }) {
                        WnacgCover(item.cover, Modifier.fillMaxWidth())
                        Text(item.title, maxLines = 2, minLines = 2,
                            overflow = TextOverflow.Ellipsis, fontSize = 12.sp,
                            lineHeight = 15.sp, modifier = Modifier.padding(top = 4.dp))
                    }
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

// MARK: detail

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WnacgDetailScreen(dest: WnacgDetailDest, router: Router) {
    val comic = dest.comic
    val rev = WnacgStore.revision
    var favourited by remember(comic.aid, rev) { mutableStateOf(WnacgStore.isFavourite(comic.aid)) }
    val lastPage = remember(comic.aid, rev) { WnacgStore.lastPage(comic.aid) }
    var info by remember(comic.aid) { mutableStateOf<WnacgDetailInfo?>(null) }
    var idCopied by remember(comic.aid) { mutableStateOf(false) }
    var comments by remember(comic.aid) { mutableStateOf<List<WnacgComment>>(emptyList()) }
    var commentSort by remember(comic.aid) { mutableStateOf("hot") }
    var commentPage by remember(comic.aid) { mutableIntStateOf(0) }
    var commentsLoading by remember(comic.aid) { mutableStateOf(false) }
    var commentsEnded by remember(comic.aid) { mutableStateOf(false) }
    var commentsFailed by remember(comic.aid) { mutableStateOf(false) }
    var commentGeneration by remember(comic.aid) { mutableIntStateOf(0) }
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val dlTask = DownloadManager.taskFor("wnacg-${comic.aid}")
    var downloaded by remember(comic.aid, dlTask?.state) {
        mutableStateOf(DownloadManager.isDownloaded(context, "wnacg-${comic.aid}"))
    }
    // Read-only comments (10/page); generation guard drops stale
    // responses when the sort flips mid-flight.
    suspend fun loadComments(reset: Boolean, sort: String = commentSort) {
        if (commentsLoading && !reset) return
        if (!reset && commentPage == 0) return
        if (reset) {
            commentGeneration++
            // Clear the previous sort's list up front: if this load
            // fails, the old comments must not stay on screen under the
            // new sort, and a later load-more must not append the new
            // sort's next page onto the old sort's list.
            comments = emptyList()
            commentPage = 0
            commentsEnded = false
        }
        val generation = commentGeneration
        commentsLoading = true
        commentsFailed = false
        val next = if (reset) 1 else commentPage + 1
        try {
            val items = WnacgClient.comments(comic.aid, sort, next)
            if (generation != commentGeneration) return
            comments = if (reset) items else {
                val seen = comments.mapTo(HashSet()) { it.cid }
                comments + items.filter { it.cid !in seen }
            }
            commentPage = next
            commentsEnded = items.size < 10
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (generation == commentGeneration) commentsFailed = true
        } finally {
            if (generation == commentGeneration) commentsLoading = false
        }
    }
    LaunchedEffect(comic.aid) {
        // Best effort: category/uploader/tags/intro fill in when the
        // detail HTML arrives; failure never blocks reading.
        if (info == null) info = runCatching { WnacgClient.detail(comic.aid) }.getOrNull()
    }
    LaunchedEffect(comic.aid) {
        if (commentPage == 0) loadComments(reset = true)
    }

    Column(Modifier.fillMaxSize()) {
    TopBar(title = "详情") { router.pop() }
    LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            // Blurred cover header with the cover card centred (iOS layout).
            Box(Modifier.fillMaxWidth().height(250.dp)) {
                if (comic.cover.isNotEmpty()) {
                    AsyncImage(model = wnacgImageRequest(comic.cover),
                        contentDescription = null, contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().blur(24.dp).alpha(0.55f))
                }
                WnacgCover(comic.cover,
                    Modifier.width(150.dp).align(Alignment.Center))
            }
        }
        item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                Text(comic.title, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (idCopied) "ID wnacg${comic.aid} ✓ 已复制"
                         else "ID wnacg${comic.aid} ⧉",
                        fontSize = 12.sp, color = Pink,
                        modifier = Modifier.clickable {
                            clipboard.setText(AnnotatedString("wnacg${comic.aid}"))
                            idCopied = true
                            scope.launch { delay(1500); idCopied = false }
                        })
                    val displayPages = if ((info?.pages ?: 0) > 0) info!!.pages else comic.pages
                    val meta = buildList {
                        if ((info?.favourites ?: 0) > 0) add("收藏 ${info!!.favourites}")
                        if (displayPages > 0) add("$displayPages 页")
                        if (comic.date.isNotEmpty()) add(comic.date)
                    }.joinToString(" · ")
                    if (meta.isNotEmpty()) Text(" · $meta", fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = {
                            router.push(WnacgReaderDest(comic, lastPage ?: 1))
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Pink),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f).height(50.dp),
                    ) {
                        Text(lastPage?.let { "继续阅读 第${it}页" } ?: "开始阅读",
                            color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                    Surface(shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.size(50.dp).clickable {
                            favourited = WnacgStore.toggleFavourite(comic)
                        }) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                if (favourited) Icons.Default.Favorite
                                else Icons.Default.FavoriteBorder,
                                contentDescription = "收藏", tint = Pink,
                                modifier = Modifier.size(24.dp))
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                // Download whole book to PDF (iOS build 108 placement:
                // below the read/favourite row, same state language).
                when {
                    downloaded || dlTask?.state == DownloadManager.State.DONE -> {
                        Surface(shape = RoundedCornerShape(12.dp),
                            color = Color(0xFF2ECC71).copy(alpha = 0.15f),
                            modifier = Modifier.fillMaxWidth().height(48.dp)) {
                            Row(horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxSize()) {
                                Icon(Icons.Default.CheckCircle, contentDescription = null,
                                    tint = Color(0xFF2ECC71), modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("已下载", color = Color(0xFF2ECC71),
                                    fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    dlTask?.state == DownloadManager.State.RUNNING -> {
                        Column {
                            Text(if (dlTask.total > 0)
                                    "下载中 ${dlTask.done}/${dlTask.total} 页" else "下载中…",
                                fontSize = 13.sp, color = Pink)
                            if (dlTask.total > 0) {
                                LinearProgressIndicator(
                                    progress = { dlTask.done.toFloat() / dlTask.total },
                                    color = Pink,
                                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                            }
                        }
                    }
                    else -> {
                        OutlinedButton(
                            onClick = {
                                DownloadManager.enqueueWnacg(context, comic,
                                    info?.categoryName ?: "")
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth().height(48.dp)) {
                            Icon(Icons.Default.Download, contentDescription = null,
                                tint = Pink, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (dlTask?.state == DownloadManager.State.FAILED)
                                    "下载失败，点击重试" else "下载全本",
                                color = Pink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        }
                        if (dlTask?.state == DownloadManager.State.FAILED && dlTask.error != null) {
                            Text(dlTask.error!!, fontSize = 12.sp, color = Pink,
                                modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                }
                val d = info
                if (d != null) {
                    if (d.categoryName.isNotEmpty() || d.uploader.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (d.categoryName.isNotEmpty()) {
                                Surface(shape = RoundedCornerShape(50),
                                    color = Pink.copy(alpha = 0.15f),
                                    modifier = Modifier.clickable(enabled = d.categoryId != null) {
                                        d.categoryId?.let { cid ->
                                            router.push(WnacgListDest(d.categoryName,
                                                "cate", cid.toString()))
                                        }
                                    }) {
                                    Text(d.categoryName, fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium, color = Pink,
                                        modifier = Modifier.padding(
                                            horizontal = 10.dp, vertical = 5.dp))
                                }
                            }
                            if (d.uploader.isNotEmpty()) {
                                Text("上傳者：${d.uploader}" +
                                        if (d.uploaderId.isNotEmpty()) " ›" else "",
                                    fontSize = 12.sp, color = Pink,
                                    modifier = Modifier.clickable(
                                        enabled = d.uploaderId.isNotEmpty()) {
                                        router.push(WnacgUploaderDest(d.uploaderId, d.uploader))
                                    })
                            }
                        }
                    }
                    if (d.tags.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        WnacgSectionHeader("标签")
                        Spacer(Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            d.tags.forEach { tag ->
                                Surface(shape = RoundedCornerShape(50),
                                    color = MaterialTheme.colorScheme.surface,
                                    border = androidx.compose.foundation.BorderStroke(
                                        1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier.clickable {
                                        router.push(WnacgListDest(tag.name, "tag", tag.path))
                                    }) {
                                    Text(tag.name, fontSize = 13.sp,
                                        modifier = Modifier.padding(
                                            horizontal = 12.dp, vertical = 6.dp))
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    WnacgSectionHeader("简介")
                    Spacer(Modifier.height(8.dp))
                    Text(d.intro.ifEmpty { "暂无简介" }, fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (d.related.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        WnacgSectionHeader("看过这本的人也看了")
                        Spacer(Modifier.height(8.dp))
                        WnacgRelatedGrid(d.related, router)
                    }
                    if (d.similar.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        WnacgSectionHeader("相似标签推荐")
                        Spacer(Modifier.height(8.dp))
                        WnacgRelatedGrid(d.similar, router)
                    }
                }
                Spacer(Modifier.height(12.dp))
                WnacgCommentsSection(
                    comments = comments,
                    sort = commentSort,
                    loading = commentsLoading,
                    ended = commentsEnded,
                    failed = commentsFailed,
                    onSortChange = { sort ->
                        if (sort != commentSort) {
                            commentSort = sort
                            scope.launch { loadComments(reset = true, sort = sort) }
                        }
                    },
                    onRetry = { scope.launch { loadComments(reset = true) } },
                    onLoadMore = { scope.launch { loadComments(reset = false) } },
                )
            }
        }
    }
    }
}

@Composable
private fun WnacgCommentsSection(
    comments: List<WnacgComment>,
    sort: String,
    loading: Boolean,
    ended: Boolean,
    failed: Boolean,
    onSortChange: (String) -> Unit,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            WnacgSectionHeader("评论")
            Spacer(Modifier.weight(1f))
            // 热门 / 最新 segmented control (iOS placement).
            Surface(shape = RoundedCornerShape(9.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.width(132.dp)) {
                Row(Modifier.padding(2.dp)) {
                    listOf("hot" to "热门", "new" to "最新").forEach { (value, label) ->
                        val sel = sort == value
                        Surface(shape = RoundedCornerShape(7.dp),
                            color = if (sel) Pink else Color.Transparent,
                            modifier = Modifier.weight(1f)
                                .clickable { onSortChange(value) }) {
                            Box(Modifier.fillMaxWidth().padding(vertical = 5.dp),
                                contentAlignment = Alignment.Center) {
                                Text(label, fontSize = 13.sp,
                                    fontWeight = if (sel) FontWeight.SemiBold
                                                 else FontWeight.Normal,
                                    color = if (sel) Color.White
                                            else MaterialTheme.colorScheme.onSurface)
                            }
                        }
                    }
                }
            }
        }
        when {
            loading && comments.isEmpty() -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(color = Pink, modifier = Modifier.size(18.dp))
                Text("加载评论中…", fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            failed && comments.isEmpty() -> Text("评论加载失败，点此重试",
                fontSize = 14.sp, color = Pink,
                modifier = Modifier.clickable { onRetry() }.padding(vertical = 4.dp))
            comments.isEmpty() -> Text("还没有评论", fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            else -> {
                comments.forEach { WnacgCommentRow(it) }
                if (!ended) {
                    Surface(shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                            .clickable(enabled = !loading) { onLoadMore() }) {
                        Box(Modifier.fillMaxWidth().padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center) {
                            if (loading) {
                                CircularProgressIndicator(color = Pink,
                                    modifier = Modifier.size(18.dp))
                            } else {
                                Text("加载更多评论", fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium, color = Pink)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WnacgCommentRow(comment: WnacgComment) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.padding(vertical = 4.dp)) {
        Box(Modifier.size(36.dp).clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)) {
            if (comment.avatar.isNotEmpty()) {
                AsyncImage(model = wnacgImageRequest(comment.avatar),
                    contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize())
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(comment.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                if (comment.time.isNotEmpty()) {
                    Text(comment.time, fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (comment.text.isNotEmpty()) {
                Text(comment.text, fontSize = 14.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.ThumbUp, contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp))
                    Text("${comment.up}", fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.ThumbDown, contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp))
                    Text("${comment.down}", fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (comment.replies.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant
                            .copy(alpha = 0.5f))
                        .padding(10.dp)) {
                    comment.replies.forEach { reply ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(if (reply.replyTo.isEmpty()) reply.name
                                 else "${reply.name} 回复 @${reply.replyTo}",
                                fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            if (reply.text.isNotEmpty()) {
                                Text(reply.text, fontSize = 12.sp)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                if (reply.time.isNotEmpty()) {
                                    Text(reply.time, fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme
                                            .onSurfaceVariant)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(3.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.ThumbUp,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme
                                            .onSurfaceVariant,
                                        modifier = Modifier.size(12.dp))
                                    Text("${reply.up}", fontSize = 11.sp,
                                        color = MaterialTheme.colorScheme
                                            .onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun WnacgUploaderScreen(dest: WnacgUploaderDest, router: Router) {
    var items by remember(dest.uid) { mutableStateOf<List<WnacgComic>>(emptyList()) }
    var loading by remember(dest.uid) { mutableStateOf(false) }
    var ended by remember(dest.uid) { mutableStateOf(false) }
    var loadFailed by remember(dest.uid) { mutableStateOf(false) }
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()

    suspend fun loadMore() {
        if (loading || ended) return
        loading = true
        loadFailed = false
        try {
            val next = WnacgClient.uploaderWorks(dest.uid, items.lastOrNull()?.aid)
            val known = items.mapTo(HashSet()) { it.aid }
            val fresh = next.filter { it.aid !in known }
            if (fresh.isEmpty()) ended = true
            items = items + fresh
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { loadFailed = true }
        finally { loading = false }
    }
    LaunchedEffect(dest.uid) { if (items.isEmpty()) scope.launch { loadMore() } }
    val shouldLoadMore by remember(dest.uid) {
        derivedStateOf {
            val info = gridState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            !ended && !loading && items.isNotEmpty() && last >= items.size - 6
        }
    }
    // Same self-cancellation guard as WnacgPagedGrid: flipping `loading`
    // flips shouldLoadMore, which must not cancel the in-flight load.
    LaunchedEffect(shouldLoadMore) { if (shouldLoadMore) scope.launch { loadMore() } }

    Column(Modifier.fillMaxSize()) {
        TopBar(title = dest.name.ifEmpty { "上传者作品" }) { router.pop() }
        when {
            loadFailed && items.isEmpty() -> Box(Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center) {
                Text("加载失败，点击重试", color = Pink, fontWeight = FontWeight.Medium,
                    modifier = Modifier.clickable { scope.launch { loadMore() } }
                        .padding(16.dp))
            }
            items.isEmpty() && ended -> Box(Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center) {
                Text("没有作品", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items.isEmpty() -> Box(Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Pink)
                    Spacer(Modifier.height(12.dp))
                    Text("加载中…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            else -> LazyVerticalGrid(GridCells.Fixed(3), state = gridState,
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(items, key = { it.aid }) { WnacgCell(it, router) }
                if (loading) item(span = { GridItemSpan(3) }) {
                    Box(Modifier.fillMaxWidth().padding(12.dp),
                        contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Pink)
                    }
                }
            }
        }
    }
}

// MARK: reader (scroll / page modes, brightness, progress jump —
// mirrors the JM reader; mode, RTL and brightness share Settings)

@Composable
fun WnacgReaderScreen(dest: WnacgReaderDest, router: Router) {
    val comic = dest.comic
    var urls by remember(comic.aid) { mutableStateOf<List<String>>(emptyList()) }
    var loadFailed by remember(comic.aid) { mutableStateOf(false) }
    var chromeVisible by remember { mutableStateOf(true) }
    var currentPage by remember(comic.aid) { mutableIntStateOf(1) }
    var mode by remember { mutableStateOf(Settings.readerMode) }
    var rtl by remember { mutableStateOf(Settings.readerRtl) }
    var scrub by remember(comic.aid) { mutableStateOf<Float?>(null) }
    var failedPages by remember(comic.aid) { mutableStateOf<Set<Int>>(emptySet()) }
    var retryNonce by remember(comic.aid) { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { urls.size })
    val scope = rememberCoroutineScope()
    ReaderBrightnessEffect()

    fun recordPage(p: Int) {
        if (urls.isEmpty() || p !in 1..urls.size || p == currentPage) return
        currentPage = p
        WnacgStore.record(comic, p)
        ReadingStats.recordPage("wnacg-${comic.aid}", p - 1, urls.size)
    }

    suspend fun load() {
        loadFailed = false
        try {
            urls = WnacgClient.pageUrls(comic.aid, expectedPages = comic.pages)
            currentPage = dest.startPage.coerceIn(1, maxOf(1, urls.size))
            WnacgStore.record(comic, currentPage)
            ReadingStats.recordChapter("wnacg-${comic.aid}", "wnacg-${comic.aid}")
            ReadingStats.recordPage("wnacg-${comic.aid}", currentPage - 1, urls.size)
            if (currentPage > 1) {
                if (mode == "page") pagerState.scrollToPage(currentPage - 1)
                else listState.scrollToItem(currentPage - 1)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { loadFailed = true }
    }
    LaunchedEffect(comic.aid) { if (urls.isEmpty()) load() }
    LaunchedEffect(comic.aid) {
        while (true) { delay(10_000); ReadingStats.addSeconds(10) }
    }

    // Track the visible page for the chrome counter + history (both modes).
    val firstVisible by remember { derivedStateOf { listState.firstVisibleItemIndex } }
    LaunchedEffect(firstVisible) {
        if (mode != "page" && urls.isNotEmpty() && firstVisible in urls.indices) {
            recordPage(firstVisible + 1)
        }
    }
    LaunchedEffect(pagerState.currentPage) {
        if (mode == "page" && urls.isNotEmpty()) recordPage(pagerState.currentPage + 1)
    }

    fun jumpTo(page: Int) {
        if (urls.isEmpty()) return
        val target = page.coerceIn(1, urls.size)
        scope.launch {
            if (mode == "page") pagerState.animateScrollToPage(target - 1)
            else listState.scrollToItem(target - 1)
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when {
            loadFailed -> Column(Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text("加载失败", fontWeight = FontWeight.Bold, color = Color.White)
                Spacer(Modifier.height(12.dp))
                TextButton(onClick = { scope.launch { load() } }) {
                    Text("重试", color = Pink)
                }
            }
            urls.isEmpty() -> CircularProgressIndicator(color = Color.White,
                modifier = Modifier.align(Alignment.Center))
            mode == "page" -> Box(Modifier.fillMaxSize()) {
                HorizontalPager(state = pagerState, reverseLayout = rtl,
                    modifier = Modifier.fillMaxSize()) { p ->
                    WnacgReaderPage(urls[p], fillScreen = true,
                        externalRetry = retryNonce,
                        onFailedChange = { failed ->
                            if (failed && p !in failedPages) failedPages += p else if (!failed && p in failedPages) failedPages -= p
                        })
                }
                // Side tap zones step a page, center toggles chrome;
                // a failed current page retries on any tap.
                Row(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(0.3f).fillMaxHeight().pointerInput(comic.aid, rtl) {
                        detectTapGestures {
                            if (pagerState.currentPage in failedPages) retryNonce++
                            else jumpTo(pagerState.currentPage + 1 + if (rtl) 1 else -1)
                        }
                    })
                    Box(Modifier.weight(0.4f).fillMaxHeight().pointerInput(comic.aid) {
                        detectTapGestures {
                            if (pagerState.currentPage in failedPages) retryNonce++
                            else chromeVisible = !chromeVisible
                        }
                    })
                    Box(Modifier.weight(0.3f).fillMaxHeight().pointerInput(comic.aid, rtl) {
                        detectTapGestures {
                            if (pagerState.currentPage in failedPages) retryNonce++
                            else jumpTo(pagerState.currentPage + 1 + if (rtl) -1 else 1)
                        }
                    })
                }
            }
            else -> Box(
                Modifier.fillMaxSize().pointerInput(comic.aid) {
                    detectTapGestures { offset ->
                        val inCenter = offset.x in size.width * 0.3f..size.width * 0.7f &&
                            offset.y in size.height / 3f..size.height * 2f / 3f
                        if (inCenter && !listState.isScrollInProgress) {
                            chromeVisible = !chromeVisible
                        }
                    }
                }
            ) {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    items(urls.size, key = { it }) { index ->
                        WnacgReaderPage(urls[index], fillScreen = false,
                            externalRetry = retryNonce,
                            onFailedChange = { failed ->
                                if (failed && index !in failedPages) failedPages += index else if (!failed && index in failedPages) failedPages -= index
                            })
                    }
                    item {
                        Box(Modifier.fillMaxWidth().padding(vertical = 24.dp),
                            contentAlignment = Alignment.Center) {
                            Text("— 本话完 —", fontSize = 12.sp, color = Color.Gray)
                        }
                    }
                }
            }
        }

        if (chromeVisible && urls.isNotEmpty()) {
            Column(
                Modifier.fillMaxWidth().align(Alignment.TopCenter)
                    .background(Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = 0.75f), Color.Transparent)))
                    .windowInsetsPadding(WindowInsets.statusBars)
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { router.pop() }) {
                        Text("‹ 返回", color = Pink, fontSize = 15.sp)
                    }
                    Text(comic.title, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                        color = Color.White, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text("$currentPage / ${urls.size}", fontSize = 12.sp,
                        color = Color.White.copy(alpha = 0.8f))
                    ReaderBrightnessButton()
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = {
                        mode = if (mode == "page") "scroll" else "page"
                        Settings.updateReaderMode(mode)
                        scope.launch {
                            if (mode == "page") pagerState.scrollToPage(currentPage - 1)
                            else listState.scrollToItem(currentPage - 1)
                        }
                    }) {
                        Text(if (mode == "page") "翻页模式 · 切回滚动" else "滚动模式 · 切到翻页",
                            color = Pink, fontSize = 12.sp)
                    }
                    Spacer(Modifier.weight(1f))
                    if (mode == "page") {
                        TextButton(onClick = {
                            rtl = !rtl
                            Settings.updateReaderRtl(rtl)
                        }) {
                            Text(if (rtl) "方向：从右往左" else "方向：从左往右",
                                color = Pink, fontSize = 12.sp)
                        }
                    }
                }
            }

            // Bottom progress bar: drag to scrub, release to jump.
            Column(
                Modifier.fillMaxWidth().align(Alignment.BottomCenter)
                    .background(Brush.verticalGradient(
                        listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f))))
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${(scrub ?: currentPage.toFloat()).toInt()}",
                        fontSize = 12.sp, color = Color.White)
                    if (urls.size >= 2) {
                        Slider(
                            value = scrub ?: currentPage.toFloat(),
                            onValueChange = { scrub = it },
                            onValueChangeFinished = {
                                val target = (scrub ?: currentPage.toFloat()).toInt()
                                scrub = null
                                jumpTo(target)
                            },
                            valueRange = 1f..urls.size.toFloat(),
                            steps = if (urls.size > 2) urls.size - 2 else 0,
                            colors = SliderDefaults.colors(
                                thumbColor = Pink, activeTrackColor = Pink),
                            modifier = Modifier.weight(1f)
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    Text("${urls.size}", fontSize = 12.sp, color = Color.White)
                }
            }
        }
    }
}

@Composable
private fun WnacgReaderPage(
    url: String,
    fillScreen: Boolean,
    externalRetry: Int,
    onFailedChange: (Boolean) -> Unit,
) {
    // Placeholder holds a 3:4 slot until the page lands, then the slot
    // adopts the image's real aspect so nothing is cropped.
    var ratio by remember(url) { mutableFloatStateOf(3f / 4f) }
    var failed by remember(url) { mutableStateOf(false) }
    var loading by remember(url) { mutableStateOf(true) }
    var retryTick by remember(url) { mutableIntStateOf(0) }
    LaunchedEffect(externalRetry) {
        if (externalRetry > 0 && failed) {
            failed = false
            loading = true
            retryTick++
        }
    }
    Box(
        Modifier.fillMaxWidth()
            .then(if (fillScreen) Modifier.fillMaxHeight() else Modifier)
            .background(Color.White.copy(alpha = 0.07f)),
        contentAlignment = Alignment.Center
    ) {
        if (failed) {
            Box(
                Modifier.fillMaxWidth().aspectRatio(0.72f)
                    .clickable {
                        failed = false
                        loading = true
                        onFailedChange(false)
                        retryTick++
                    },
                contentAlignment = Alignment.Center
            ) {
                Text("这一页加载失败，点此重试", color = Pink, fontSize = 12.sp)
            }
        } else {
            AsyncImage(model = wnacgImageRequest(url, retryTick),
                contentDescription = null,
                contentScale = ContentScale.FillWidth,
                onSuccess = { state ->
                    val size = state.painter.intrinsicSize
                    if (size.width > 0 && size.height > 0) ratio = size.width / size.height
                    loading = false
                    onFailedChange(false)
                },
                onError = {
                    loading = false
                    failed = true
                    onFailedChange(true)
                },
                modifier = Modifier.fillMaxWidth().aspectRatio(ratio))
            if (loading) CircularProgressIndicator(color = Pink)
        }
    }
}
