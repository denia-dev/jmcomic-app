package com.denia.jmreader

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// JM Web API — protocol reverse-engineered & verified live 2026-11-01/02.
// Signing: Token = md5(ts + seed); Tokenparam = "<ts>,<jm3_version>".
// Response data = base64(AES-256-ECB/PKCS7(json)), key = Token hex string as UTF-8.
object JmApi {
    private const val SEED = "185Hcomic3PAPP7R"
    private const val DOMAIN_FILE_SECRET = "diosfjckwpqpdfjkvnqQjsik" // public client key, ships in every open JM client
    @Volatile var apiHost = "www.cdnbtd.net"
    @Volatile var imgHost = "cdn-msp.jmdanjonproxy.vip"
    @Volatile var version = "2.1.12"

    @Volatile var authToken: String? = null   // jwt
    @Volatile var authCookie: String? = null  // AVS value ("s" from login)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    /** Fast client for API host probing / selection so a black-holed node
     *  never stalls startup or host switching for 45s. */
    private val probeClient: OkHttpClient = client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()
    /** Image hosts fail fast so pool rotation reaches a working host in
     *  seconds, not minutes: a black-holed host used to burn the full
     *  15s connect + 30s read timeout before the next one was tried. */
    val imgClient: OkHttpClient = client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()
    private val bootstrapMutex = Mutex()
    @Volatile private var bootstrapped = false

    class ApiException(message: String, val statusCode: Int = 0) : Exception(message)

    /** 仅网络异常或 5xx 才触发域名熔断；404/403 等单页资源错误不误伤健康节点。 */
    private fun shouldCooldownHost(e: Throwable): Boolean = when (e) {
        is IOException -> true
        is ApiException -> e.statusCode == 0 || e.statusCode >= 500
        else -> false
    }

    /** 传输故障、边缘返回非 JSON 拦截页或 403/408/429/5xx 时换线重试；
     *  明确的业务错误（如 400/401/404）直接透出，不无意义轮询。 */
    private fun shouldSwitchApiHost(e: Throwable): Boolean = when (e) {
        is IOException -> true
        is org.json.JSONException -> true
        is ApiException -> e.statusCode == 0 || e.statusCode == 403 ||
            e.statusCode == 408 || e.statusCode == 429 || e.statusCode >= 500
        else -> false
    }

    /** Body 读取也收进可取消协程：竞速取消时 call.cancel() 全程有效，
     *  慢节点不会拖住整轮竞速。 */
    private suspend fun <T> OkHttpClient.executeCancellable(
        req: Request,
        read: (Response) -> T,
    ): T = suspendCancellableCoroutine { cont ->
        val call = newCall(req)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                if (!cont.isActive) { response.close(); return }
                try {
                    val result = response.use { read(it) }
                    if (cont.isActive) cont.resume(result)
                } catch (e: Throwable) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }
        })
    }

    private fun md5(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    private fun tokenPair(): Pair<String, String> {
        val ts = (System.currentTimeMillis() / 1000).toString()
        return md5(ts + SEED) to "$ts,$version"
    }

    private fun decrypt(dataB64: String, token: String): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(token.toByteArray(Charsets.UTF_8), "AES"))
        val plain = cipher.doFinal(Base64.decode(dataB64, Base64.DEFAULT))
        return String(plain, Charsets.UTF_8)
    }

    suspend fun bootstrap() {
        if (bootstrapped) return
        selectHost(emptySet())
    }

    /** 3 节点分波竞速 /setting（走 probeClient 快速超时）：手动线路且未在
     *  [failedHosts] 中时先单试一次，其余排除已失败节点后每波 3 个竞速。
     *  仅在真正选出可用节点时置 bootstrapped=true，全挂时保持 false 以便下次重选。 */
    private suspend fun selectHost(failedHosts: Set<String>): Boolean {
        return bootstrapMutex.withLock {
            if (failedHosts.isEmpty() && bootstrapped) return@withLock true
            val pool = Lines.orderedApiHosts()
            val ordered = if (failedHosts.isEmpty()) pool
                          else pool.filter { it !in failedHosts }
            if (ordered.isEmpty()) {
                bootstrapped = false
                return@withLock false
            }
            val tried = HashSet<String>()
            if (Lines.apiManual.isNotEmpty() && Lines.apiManual !in failedHosts && ordered.contains(Lines.apiManual)) {
                val manual = Lines.apiManual
                tried.add(manual)
                try {
                    val d = request("GET", "setting", emptyMap(), null,
                        skipBootstrap = true, host = manual, httpClient = probeClient)
                    applySelectedHost(manual, d)
                    bootstrapped = true
                    return@withLock true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { /* 手动线路失败，继续分波竞速其余节点 */ }
            }
            val candidates = ordered.filter { it !in tried }
            for (wave in candidates.chunked(3)) {
                val won = coroutineScope {
                    val winner = CompletableDeferred<Pair<String, JSONObject>?>()
                    val remaining = AtomicInteger(wave.size)
                    val jobs = wave.map { host ->
                        launch(Dispatchers.IO) {
                            try {
                                val d = request("GET", "setting", emptyMap(), null,
                                    skipBootstrap = true, host = host, httpClient = probeClient)
                                winner.complete(host to d)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                if (remaining.decrementAndGet() == 0) winner.complete(null)
                            }
                        }
                    }
                    val res = winner.await()
                    jobs.forEach { it.cancel() }
                    res
                }
                if (won != null) {
                    applySelectedHost(won.first, won.second)
                    bootstrapped = true
                    return@withLock true
                }
            }
            bootstrapped = false
            false
        }
    }

    private fun applySelectedHost(host: String, d: JSONObject) {
        apiHost = host
        Lines.preferredApi = host
        version = d.optString("jm3_version", version)
        d.optString("img_host").takeIf { it.isNotEmpty() }?.let { Lines.noteSettingImgHost(it) }
    }

    /** Signed GET; returns decrypted `data` as JSONObject (or throws). */
    suspend fun call(path: String, params: Map<String, String> = emptyMap()): JSONObject =
        request("GET", path, params, null)

    /** Signed form POST. [retryable] is only for idempotent endpoints
     *  (login, daily check-in): re-sending them after a lost response is a
     *  no-op server-side. Toggle-style POSTs (favorite) must stay
     *  single-attempt — a blind retry could execute the operation twice. */
    suspend fun callForm(path: String, form: Map<String, String>, retryable: Boolean = false): JSONObject =
        request("POST", path, emptyMap(), form, retryable = retryable)

    /** Signed GET for endpoints whose decrypted `data` is a bare JSON array
     *  (promote / latest / random_recommend — shapes verified live 2026-11-02). */
    suspend fun callArray(path: String, params: Map<String, String> = emptyMap()): JSONArray {
        val d = requestData("GET", path, params, null, skipBootstrap = false)
        return d as? JSONArray ?: JSONArray()
    }

    private suspend fun request(
        method: String,
        path: String,
        params: Map<String, String>,
        form: Map<String, String>?,
        skipBootstrap: Boolean = false,
        host: String? = null,
        retryable: Boolean = false,
        httpClient: OkHttpClient = client,
    ): JSONObject {
        val d = requestData(method, path, params, form, skipBootstrap, host, retryable, httpClient)
        return d as? JSONObject ?: JSONObject()
    }

    private suspend fun requestData(
        method: String,
        path: String,
        params: Map<String, String>,
        form: Map<String, String>?,
        skipBootstrap: Boolean = false,
        host: String? = null,
        retryable: Boolean = false,
        httpClient: OkHttpClient = client,
    ): Any {
        if (skipBootstrap) return executeOnce(method, path, params, form, host ?: apiHost, httpClient)
        bootstrap()
        // Toggle-style POSTs stay single-attempt: if the server accepted the
        // request but the response was lost, retrying can execute the
        // operation twice. GETs and idempotent POSTs (retryable) rotate
        // hosts and retry — JM's edge cuts connections or returns 403/HTML
        // challenge pages on some VPN exits.
        if (method == "POST" && !retryable) {
            return try {
                executeOnce(method, path, params, form, apiHost, httpClient)
            } catch (e: java.io.IOException) {
                throw ApiException("网络连接失败，请检查网络后重试")
            }
        }
        val failedHosts = HashSet<String>()
        var lastError: Throwable? = null
        for (attempt in 0..2) {
            val currentHost = apiHost
            try {
                return executeOnce(method, path, params, form, currentHost, httpClient)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!shouldSwitchApiHost(e)) throw e
                lastError = e
                failedHosts.add(currentHost)
                if (attempt == 2) break
                if (!selectHost(failedHosts)) break
            }
        }
        if (lastError is ApiException && !lastError.message.isNullOrBlank()) {
            throw lastError
        }
        throw ApiException("网络连接失败，请检查网络后重试")
    }

    private suspend fun executeOnce(
        method: String,
        path: String,
        params: Map<String, String>,
        form: Map<String, String>?,
        host: String = apiHost,
        httpClient: OkHttpClient = client,
    ): Any {
        val (token, tokenParam) = tokenPair()
        val allParams = mapOf("lang" to "TW") + params
        val url = StringBuilder("https://$host/$path")
        url.append("?")
        url.append(allParams.entries.joinToString("&") { "${it.key}=${java.net.URLEncoder.encode(it.value, "UTF-8")}" })
        // Header set must mirror the verified web-client fingerprint exactly:
        // probes with a plain Android UA (and no Origin/Referer) hang at the API edge.
        val builder = Request.Builder().url(url.toString())
            .header("token", token)
            .header("tokenparam", tokenParam)
            .header("User-Agent", "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.7 Mobile/15E148 Safari/604.1")
            .header("Accept", "*/*")
            .header("Origin", "https://jmapp3.cc")
            .header("Referer", "https://jmapp3.cc/")
            .header("Accept-Language", "zh-CN,zh-Hans;q=0.9")
        authToken?.let { builder.header("Authorization", "Bearer $it") }
        authCookie?.let { builder.header("Cookie", "AVS=$it") }
        if (method == "POST") {
            val fb = FormBody.Builder()
            form?.forEach { (k, v) -> fb.add(k, v) }
            builder.post(fb.build())
        }
        return httpClient.executeCancellable(builder.build()) { resp ->
            val httpCode = resp.code
            val body = resp.body?.string() ?: throw ApiException("空响应", httpCode)
            val env = try {
                JSONObject(body)
            } catch (_: Exception) {
                throw ApiException("线路响应异常 ($httpCode)", if (resp.isSuccessful) 0 else httpCode)
            }
            val code = env.optInt("code", -1)
            if (!resp.isSuccessful || code != 200) {
                val errCode = if (code > 0 && code != 200) code else httpCode
                val msg = env.optString("errorMsg", "请求失败 ($errCode)")
                throw ApiException(msg.ifEmpty { "请求失败 ($errCode)" }, errCode)
            }
            val data = env.opt("data") ?: throw ApiException("无数据")
            when (data) {
                is JSONObject -> data
                is JSONArray -> data
                is String -> {
                    if (data.isEmpty()) JSONObject()
                    else try {
                        val text = decrypt(data, token).trim()
                        if (text.startsWith("[")) JSONArray(text) else JSONObject(text)
                    } catch (e: Exception) { JSONObject().put("_raw", data) }
                }
                else -> JSONObject().put("_raw", data.toString())
            }
        }
    }

    // ---------- endpoints ----------
    suspend fun promote(): List<Pair<String, List<Album>>> {
        // Live shape: bare array of sections {title, content[]} (verified 2026-11-02).
        val arr = callArray("promote")
        val out = mutableListOf<Pair<String, List<Album>>>()
        for (i in 0 until arr.length()) {
            val sec = arr.optJSONObject(i) ?: continue
            val title = sec.optString("title")
            val items = parseAlbums(sec.optJSONArray("content"))
            if (items.isNotEmpty()) out.add(title to items)
        }
        return out
    }

    suspend fun latest(page: Int): List<Album> = parseAlbums(callArray("latest", mapOf("page" to page.toString())))

    /** order: mr 最新 / mv 最多观看 / tf 最多爱心 / mp 最多图片;
     *  mainTag: 0 全部 / 1 作品 / 2 作者 / 3 标签 / 4 登场人物.
     *  A pure-numeric query answers with redirect_aid instead of results. */
    suspend fun search(query: String, page: Int, order: String = "mr", mainTag: Int = 0): Triple<Int, List<Album>, String?> {
        val d = call("search", mapOf(
            "search_query" to query, "page" to page.toString(),
            "o" to order, "main_tag" to mainTag.toString()))
        val redirect = d.optString("redirect_aid").ifEmpty { null }
        return Triple(d.optInt("total"), parseAlbums(d.optJSONArray("content")), redirect)
    }

    data class Category(val slug: String, val name: String)
    suspend fun categories(): List<Category> {
        val d = call("categories")
        // Live shape: {categories: [{slug, name}...], blocks: [...]} (verified 2026-11-02).
        val arr = d.optJSONArray("categories") ?: return emptyList()
        val out = mutableListOf<Category>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(Category(o.optString("slug"), o.optString("name")))
        }
        return out
    }

    suspend fun categoryFilter(slug: String, page: Int): List<Album> =
        parseAlbums(call("categories/filter", mapOf("c" to slug, "o" to "new", "page" to page.toString())).optJSONArray("content"))

    data class RankingPage(val total: Int, val items: List<Album>)

    /** One signed GET pinned to a single host (no bootstrap, no rotation) —
     *  the ranking/chapter fallback walks the pool with fast probe timeouts. */
    private suspend fun callOnHost(path: String, params: Map<String, String>, host: String): JSONObject =
        request("GET", path, params, null, skipBootstrap = true, host = host, httpClient = probeClient)

    /** Ranking board for one period. Verified live 2026-12-04 (iOS build 87):
     *  the time window is encoded in the `o` parameter of categories/filter
     *  (mv_t / mv_w / mv_m, most-viewed within the window) with an
     *  all-category `c=""`. The separate `t` parameter is ignored by the
     *  server. List items carry no view/like counts; the board fills those
     *  in from album details. */
    suspend fun ranking(orderParam: String, page: Int): RankingPage {
        val params = mapOf("c" to "", "o" to orderParam, "page" to page.toString(), "order" to "")
        val d = call("categories/filter", params)
        val first = RankingPage(d.optInt("total"), parseAlbums(d.optJSONArray("content")))
        if (first.items.isNotEmpty()) return first
        // Same edge behaviour as the iOS chapter fallback: the winning line
        // can answer 200 with an empty content list, which the board would
        // take for a genuinely empty ranking (day board, first entry). Walk
        // the pool serially and take the first line that returns a non-empty
        // page, pinning it as preferred; only when every line agrees the
        // page is empty is the empty result believed.
        val tried = HashSet<String>()
        for (host in Lines.orderedApiHosts()) {
            if (!tried.add(host)) continue
            val raw = try { callOnHost("categories/filter", params, host) } catch (e: Exception) { continue }
            val candidate = RankingPage(raw.optInt("total"), parseAlbums(raw.optJSONArray("content")))
            if (candidate.items.isNotEmpty()) {
                Lines.preferredApi = host
                apiHost = host
                return candidate
            }
        }
        return first
    }

    suspend fun randomRecommend(): List<Album> = parseAlbums(callArray("random_recommend"))

    /** The server's random_recommend returns the same ~30 newest albums
     *  shuffled on every call (verified live 2026-11-14: three calls, one
     *  identical id set), so build our own pool like iOS: a random window
     *  of the latest feed (80 per page), deduped and shuffled. Falls back
     *  to the server list when the feed cannot be read at all. */
    suspend fun randomPool(): List<Album> {
        val start = (1..24).random()
        val seen = HashSet<String>()
        val pool = mutableListOf<Album>()
        for (p in start until start + 3) {
            val items = try { latest(p) } catch (e: Exception) { break }
            for (a in items) if (seen.add(a.id)) pool.add(a)
        }
        if (pool.isEmpty()) return randomRecommend()
        return pool.shuffled().take(36)
    }

    suspend fun album(id: String): JSONObject = call("album", mapOf("id" to id))
    private fun isReadableChapter(d: JSONObject): Boolean {
        val arr = d.optJSONArray("images") ?: return false
        for (i in 0 until arr.length()) {
            if (arr.optString(i).isNotBlank()) return true
        }
        return false
    }

    suspend fun chapter(id: String): JSONObject {
        val params = mapOf("id" to id)
        val first = call("chapter", params)
        if (isReadableChapter(first)) return first
        val tried = HashSet<String>().apply { add(apiHost) }
        for (host in Lines.orderedApiHosts()) {
            if (!tried.add(host)) continue
            val candidate = try {
                callOnHost("chapter", params, host)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { continue }
            if (isReadableChapter(candidate)) {
                Lines.preferredApi = host
                apiHost = host
                return candidate
            }
        }
        throw ApiException("章节图片列表暂不可用，请重试或切换线路")
    }

    // ---------- comments (forum, mode=manhua) — ported from iOS v2.33 ----------

    /** One flat album comment. The mobile API returns every comment flat
     *  (parent_CID is "0" in practice — threaded replies only exist on the
     *  website behind a captcha), so the list renders in server order. */
    data class Comment(
        val cid: String, val name: String, val contentHtml: String,
        val addtime: String, val photo: String, val parentId: String,
    ) {
        val stableKey: String
            get() = if (cid.isEmpty()) "$name\u0000$addtime\u0000$contentHtml" else cid
        val text: String get() = cleanText(contentHtml)
        val dateText: String get() = formatCommentDate(addtime)
    }

    data class CommentPage(
        val comments: List<Comment>, val total: Int?, val pageSize: Int, val hasMore: Boolean,
    )

    private fun jstr(o: JSONObject, k: String): String {
        val v = o.opt(k) ?: return ""
        return when (v) {
            JSONObject.NULL -> ""
            is String -> v
            else -> v.toString()
        }
    }

    private fun parseComment(o: JSONObject): Comment {
        val nick = jstr(o, "nickname")
        val user = jstr(o, "username")
        val parent = jstr(o, "parent_CID")
        return Comment(
            cid = jstr(o, "CID"),
            name = if (nick.isNotEmpty()) nick else if (user.isNotEmpty()) user else "匿名用户",
            contentHtml = jstr(o, "content"),
            addtime = jstr(o, "addtime"),
            photo = jstr(o, "photo"),
            parentId = if (parent == "0") "" else parent,
        )
    }

    /** One page of `forum` (`{list, total}`; page size learned from page 1,
     *  `total` may be absent — both quirks verified against the live API). */
    suspend fun commentsPage(aid: String, page: Int, pageSizeHint: Int = 10): CommentPage {
        val d = call("forum", mapOf("mode" to "manhua", "aid" to aid, "page" to page.toString()))
        val rows = d.optJSONArray("list") ?: throw ApiException("评论数据异常")
        val parsed = mutableListOf<Comment>()
        val seen = HashSet<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val c = parseComment(row)
            if (seen.add(c.stableKey)) parsed.add(c)
        }
        val pageSize = if (page == 1 && rows.length() > 0) rows.length() else pageSizeHint
        val total: Int? = if (d.has("total") && !d.isNull("total")) {
            val t = d.optInt("total", -1); if (t >= 0) t else null
        } else null
        val hasMore = when {
            rows.length() == 0 -> false
            total != null -> page * pageSize < total
            else -> rows.length() >= pageSize
        }
        return CommentPage(parsed, total, pageSize, hasMore)
    }

    /** Post a top-level comment; returns the server's confirmation message.
     *  Deliberately single-shot (callForm is non-retryable): if the response
     *  is lost the comment may already have landed, and re-posting would
     *  duplicate it. The caller keeps the draft on failure. Field order and
     *  the literal status=undefined match the verified web client. */
    suspend fun sendComment(aid: String, content: String): String {
        val form = LinkedHashMap<String, String>()
        form["aid"] = aid
        form["comment"] = content
        form["status"] = "undefined"
        val d = callForm("comment", form)
        val status = jstr(d, "status").lowercase()
        var msg = jstr(d, "msg")
        if (msg.isEmpty()) msg = jstr(d, "message")
        if (status.isEmpty() || status == "ok" || status == "success") {
            return if (msg.isEmpty()) "评论已发送" else msg
        }
        throw ApiException(if (msg.isEmpty()) "服务器未确认发送结果，请刷新评论后确认" else msg)
    }

    fun avatarUrl(photo: String): String? {
        if (photo.isEmpty() || photo == "null") return null
        if (!photo.all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '-' }) return null
        return "https://$imgHost/media/users/$photo"
    }

    /** Plain-text body for display: images become [图片], markup stripped,
     *  entities decoded. Mirrors the iOS cleaner step for step. */
    fun cleanText(html: String): String {
        var s = html
        fun rep(pattern: String, with: String) {
            s = s.replace(Regex(pattern, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), with)
        }
        rep("<script\\b[^>]*>[\\s\\S]*?</script\\s*>", " ")
        rep("<style\\b[^>]*>[\\s\\S]*?</style\\s*>", " ")
        rep("<img\\b[^>]*>", "[图片]")
        rep("<br\\b[^>]*>", "\n")
        rep("</(p|div|li)\\s*>", "\n")
        rep("<[^>]*>", "")
        // Numeric entities first, &amp; last (via the named pass below).
        s = decodeNumericEntities(s)
        s = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&nbsp;", " ").replace("&amp;", "&")
        s = s.replace(Regex("[ \\t]+"), " ")
        s = s.replace(Regex("\n{3,}"), "\n\n")
        return s.trim()
    }

    private fun decodeNumericEntities(s: String): String {
        var out = s
        for ((pattern, radix) in listOf("&#x([0-9a-fA-F]{1,6});" to 16, "&#(\\d{1,7});" to 10)) {
            val re = Regex(pattern, RegexOption.IGNORE_CASE)
            out = re.replace(out) { m ->
                val v = m.groupValues[1].toIntOrNull(radix) ?: return@replace m.value
                if (v in 0..0x10FFFF && !(v in 0xD800..0xDFFF)) String(Character.toChars(v)) else m.value
            }
        }
        return out
    }

    /** addtime is either unix seconds or a "Nov 29, 2026" date string —
     *  the forum endpoint renders the latter. Normalize for display. */
    fun formatCommentDate(addtime: String): String {
        val ts = addtime.toLongOrNull()
        if (ts != null && ts > 0) {
            val date = java.util.Date(ts * 1000)
            val cal = java.util.Calendar.getInstance()
            val now = java.util.Calendar.getInstance()
            cal.time = date
            val fmt = when {
                cal.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR) &&
                    cal.get(java.util.Calendar.DAY_OF_YEAR) == now.get(java.util.Calendar.DAY_OF_YEAR) ->
                    java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                cal.get(java.util.Calendar.YEAR) == now.get(java.util.Calendar.YEAR) ->
                    java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
                else -> java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            }
            val body = fmt.format(date)
            return if (fmt.toPattern() == "HH:mm") "今天 $body" else body
        }
        return try {
            val inF = java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.US)
            inF.isLenient = false
            val parsed = inF.parse(addtime.trim()) ?: return ""
            java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(parsed)
        } catch (e: Exception) { "" }
    }

    suspend fun login(username: String, password: String): JSONObject =
        callForm("login", mapOf("username" to username, "password" to password), retryable = true)

    data class Folder(val fid: String, val name: String)

    suspend fun favorites(page: Int, folderId: String = "0"): Triple<Int, List<Album>, List<Folder>> {
        val d = call("favorite", mapOf("page" to page.toString(), "folder_id" to folderId))
        // Live shape: items live under "list", not "content" (verified 2026-11-02);
        // the folder list rides along as "folder_list" [{FID, name}].
        val folders = mutableListOf<Folder>()
        d.optJSONArray("folder_list")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                folders.add(Folder(o.optString("FID"), o.optString("name")))
            }
        }
        return Triple(d.optInt("total"), parseAlbums(d.optJSONArray("list")), folders)
    }

    /** Refresh authoritative favorite state after a POST result becomes ambiguous.
     * Null means the server state could not be determined. */
    suspend fun favoriteState(aid: String): Boolean? {
        return try {
            val first = favorites(1)
            val folders = first.third.ifEmpty { listOf(Folder("0", "默认收藏")) }
            for (folder in folders) {
                var page = 1
                var total = 0
                var pageSize = 0
                do {
                    val (count, items, _) = if (page == 1 && folder.fid == "0") first
                        else favorites(page, folder.fid)
                    total = count
                    pageSize = items.size
                    if (items.any { it.id == aid }) return true
                    page++
                } while (pageSize > 0 && page <= ((total + pageSize - 1) / pageSize).coerceAtLeast(1))
            }
            false
        } catch (_: Exception) {
            null
        }
    }

    /** The favorite endpoint is a TOGGLE (verified live 2026-11-05): every
     * POST flips the server-side state and the response `type` reports what
     * actually happened ("add" / "remove"). Returns the state after the call. */
    suspend fun toggleFavorite(aid: String): Boolean {
        val d = callForm("favorite", mapOf("aid" to aid))
        val t = d.optString("type")
        if (t.isEmpty()) throw ApiException("收藏接口返回异常")
        return t == "add"
    }

    suspend fun folderAdd(name: String) {
        callForm("favorite_folder", mapOf("type" to "add", "folder_name" to name))
    }

    suspend fun folderDel(fid: String) {
        callForm("favorite_folder", mapOf("type" to "del", "folder_id" to fid))
    }

    /** A comic lives in exactly ONE folder — this moves it. */
    suspend fun folderMove(fid: String, aid: String) {
        callForm("favorite_folder", mapOf("type" to "move", "folder_id" to fid, "aid" to aid))
    }

    suspend fun daily(userId: String): JSONObject = call("daily", mapOf("user_id" to userId))
    suspend fun dailyCheck(userId: String, dailyId: String): JSONObject =
        callForm("daily_chk", mapOf("user_id" to userId, "daily_id" to dailyId), retryable = true)

    // ---------- images ----------
    fun coverUrl(id: String) = "https://${Lines.currentImgHost()}/media/albums/${id}_3x4.jpg"
    fun photoUrl(chapterId: String, file: String) = "https://${Lines.currentImgHost()}/media/photos/$chapterId/$file"

    suspend fun fetchBytes(url: String, fast: Boolean = false): ByteArray {
        val req = Request.Builder().url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36")
            .build()
        return (if (fast) imgClient else client).executeCancellable(req) { resp ->
            if (!resp.isSuccessful) throw ApiException("图片加载失败 ${resp.code}", resp.code)
            resp.body?.bytes() ?: throw ApiException("图片为空")
        }
    }

    /** 首位节点 1.5s 对冲：健康时 0 多余请求，慢时拉起 2 个备份并发；
     *  其余节点每波 3 个竞速。失败节点（网络/5xx）短时熔断沉底。 */
    suspend fun fetchPhoto(chapterId: String, file: String): ByteArray =
        fetchImagePath("media/photos/$chapterId/$file")

    /** 封面同样走图片节点对冲竞速与熔断，避免单个失效 imgHost 卡死封面加载。 */
    suspend fun fetchCover(id: String): ByteArray =
        fetchImagePath("media/albums/${id}_3x4.jpg")

    private suspend fun fetchImagePath(path: String): ByteArray {
        val hosts = Lines.orderedImgHosts()
        if (hosts.isEmpty()) throw ApiException("没有可用图片线路")
        var last: Exception? = null
        val remainingHosts: List<String> = if (!Lines.isImgHostCoolingDown(hosts.first())) {
            val hedgeGroup = hosts.take(3)
            var hedgeErr: Exception? = null
            val won = coroutineScope {
                val winner = CompletableDeferred<Pair<String, ByteArray>?>()
                val remaining = AtomicInteger(hedgeGroup.size)
                val primaryDone = CompletableDeferred<Unit>()
                val jobs = mutableListOf<kotlinx.coroutines.Job>()
                jobs += launch(Dispatchers.IO) {
                    val h = hedgeGroup[0]
                    try {
                        val b = fetchBytes("https://$h/$path", fast = true)
                        winner.complete(h to b)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        hedgeErr = e
                        if (shouldCooldownHost(e)) Lines.markImgHostFailed(h)
                        if (remaining.decrementAndGet() == 0) winner.complete(null)
                    } finally {
                        primaryDone.complete(Unit)
                    }
                }
                val backups = hedgeGroup.drop(1)
                if (backups.isNotEmpty()) {
                    jobs += launch(Dispatchers.IO) {
                        withTimeoutOrNull(1_500L) { primaryDone.await() }
                        if (winner.isCompleted) return@launch
                        backups.forEach { h ->
                            launch(Dispatchers.IO) {
                                try {
                                    val b = fetchBytes("https://$h/$path", fast = true)
                                    winner.complete(h to b)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    hedgeErr = e
                                    if (shouldCooldownHost(e)) Lines.markImgHostFailed(h)
                                    if (remaining.decrementAndGet() == 0) winner.complete(null)
                                }
                            }
                        }
                    }
                }
                val res = winner.await()
                jobs.forEach { it.cancel() }
                res
            }
            if (won != null) {
                Lines.promoteImgHost(won.first)
                return won.second
            }
            if (hedgeErr != null) last = hedgeErr
            hosts.drop(hedgeGroup.size)
        } else {
            hosts
        }
        for (wave in remainingHosts.chunked(3)) {
            var waveErr: Exception? = null
            val won = coroutineScope {
                val winner = CompletableDeferred<Pair<String, ByteArray>?>()
                val remaining = AtomicInteger(wave.size)
                val jobs = wave.map { h ->
                    launch(Dispatchers.IO) {
                        try {
                            val b = fetchBytes("https://$h/$path", fast = true)
                            winner.complete(h to b)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            waveErr = e
                            if (shouldCooldownHost(e)) Lines.markImgHostFailed(h)
                            if (remaining.decrementAndGet() == 0) winner.complete(null)
                        }
                    }
                }
                val res = winner.await()
                jobs.forEach { it.cancel() }
                res
            }
            if (won != null) {
                Lines.promoteImgHost(won.first)
                return won.second
            }
            if (waveErr != null) last = waveErr
        }
        throw last ?: ApiException("图片加载失败")
    }

    /** Raw JSON POST for our own worker endpoints (folder registry). */
    suspend fun postJson(url: String, json: String): String? = withContext(Dispatchers.IO) {
        try {
            val body = json.toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url(url).post(body).build()
            client.newCall(req).execute().use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
        } catch (e: Exception) { null }
    }

    /** Milliseconds for a /setting round trip on one host, or null on failure. */
    suspend fun probeApiHost(host: String): Long? {
        val t0 = System.nanoTime()
        return try {
            request("GET", "setting", emptyMap(), null,
                skipBootstrap = true, host = host, httpClient = probeClient)
            (System.nanoTime() - t0) / 1_000_000
        } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
    }

    /** The official domain file is base64 AES-256-ECB, key = md5(secret) hex
     *  string — the same construction as the API envelope. Returns
     *  (host, display name) lines, or null when undecodable. */
    fun decryptDomainFile(text: String): List<Pair<String, String>>? {
        return try {
            val cleaned = text.filter { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
            if (cleaned.isEmpty()) return null
            val plain = decrypt(cleaned, md5(DOMAIN_FILE_SECRET))
            val obj = JSONObject(plain)
            val pairs = obj.optJSONArray("jm3_Server")
            if (pairs != null && pairs.length() > 0) {
                val out = mutableListOf<Pair<String, String>>()
                for (i in 0 until pairs.length()) {
                    val p = pairs.optJSONArray(i) ?: continue
                    val host = p.optString(0)
                    if (host.isNotEmpty()) out.add(host to p.optString(1, host))
                }
                if (out.isNotEmpty()) return out
            }
            val servers = obj.optJSONArray("Server")
            if (servers != null && servers.length() > 0) {
                return (0 until servers.length()).map { servers.optString(it) to "线路${it + 1}" }
            }
            null
        } catch (e: Exception) { null }
    }

    // ---------- models ----------
    data class Album(
        val id: String,
        val name: String,
        val author: String,
        val tags: List<String>,
        val totalViews: String,
        val likes: String,
        val categoryTitle: String = "",
    )

    fun parseAlbums(arr: JSONArray?): List<Album> {
        if (arr == null) return emptyList()
        val out = mutableListOf<Album>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("type") == "novel") continue
            val authors = mutableListOf<String>()
            val a = o.opt("author")
            if (a is JSONArray) for (j in 0 until a.length()) authors.add(a.optString(j))
            else if (a is String && a.isNotEmpty()) authors.add(a)
            val tags = mutableListOf<String>()
            val t = o.optJSONArray("tags")
            if (t != null) for (j in 0 until t.length()) tags.add(t.optString(j))
            out.add(Album(
                id = o.optString("id"),
                name = o.optString("name"),
                author = authors.joinToString(" / "),
                tags = tags,
                totalViews = o.optString("total_views"),
                likes = o.optString("likes"),
                categoryTitle = o.optJSONObject("category")?.optString("title") ?: "",
            ))
        }
        return out
    }

    /** uid lives in the JWT payload's SESSION object. */
    fun uidFromJwt(jwt: String): String {
        return try {
            val payload = jwt.split(".")[1]
            val json = String(Base64.decode(payload, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)
            val session = JSONObject(json).optJSONObject("SESSION") ?: return ""
            session.opt("uid")?.toString() ?: ""
        } catch (e: Exception) { "" }
    }
}
