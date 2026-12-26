package com.denia.jmreader

import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
    private const val WEB_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.7 Mobile/15E148 Safari/604.1"
    @Volatile var apiHost = "www.cdnbtd.net"
    @Volatile var imgHost = "cdn-msp.jmdanjonproxy.vip"
    @Volatile var version = "2.1.12"

    @Volatile var authToken: String? = null   // jwt
    @Volatile var authCookie: String? = null  // AVS value ("s" from login)

    /** 12s per-call cap (aligned with iOS): with full-pool GET racing a
     *  stalled/blocked host can never drag a request past 12s. */
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()
    /** Fast client for API host probing / selection so a black-holed node
     *  never stalls startup or host switching for 45s. */
    private val probeClient: OkHttpClient = client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    /** Image hosts fail fast so pool rotation reaches a working host in
     *  seconds, not minutes: a black-holed host used to burn the full
     *  15s connect + 30s read timeout before the next one was tried. */
    val imgClient: OkHttpClient = client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()
    @Volatile private var versionBootstrapped = false

    class ApiException(
        message: String,
        val statusCode: Int = 0,
        val isBusinessError: Boolean = false,
    ) : Exception(message)

    /** 仅网络异常或 5xx 才触发域名熔断；404/403 等单页资源错误不误伤健康节点。 */
    private fun shouldCooldownHost(e: Throwable): Boolean = when (e) {
        is IOException -> true
        is ApiException -> e.statusCode == 0 || e.statusCode >= 500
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

    private fun recordApiWinner(host: String) {
        apiHost = host
        Lines.preferredApi = host
    }

    /** Bootstrap 只取版本（对齐 iOS）：全线竞速无签名 /setting，校验
     *  jm3_version 非空；全挂保留默认版本，绝不阻塞实际请求。 */
    suspend fun bootstrap() {
        if (versionBootstrapped) return
        val hosts = Lines.orderedApiHosts()
        if (hosts.isEmpty()) { versionBootstrapped = true; return }
        val found = coroutineScope {
            val winner = CompletableDeferred<String?>()
            val remaining = AtomicInteger(hosts.size)
            val jobs = hosts.map { host ->
                launch(Dispatchers.IO) {
                    val v = try { fetchVersion(host) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Throwable) { null }
                    if (v != null) winner.complete(v)
                    else if (remaining.decrementAndGet() == 0) winner.complete(null)
                }
            }
            val res = winner.await()
            jobs.forEach { it.cancel() }
            res
        }
        if (!found.isNullOrBlank()) version = found
        versionBootstrapped = true
    }

    private suspend fun fetchVersion(host: String): String? {
        val req = Request.Builder()
            .url("https://$host/setting?app_img_shunt=1&lang=TW")
            .header("User-Agent", WEB_UA)
            .header("Accept", "*/*")
            .header("Origin", "https://jmapp3.cc")
            .header("Referer", "https://jmapp3.cc/")
            .header("Accept-Language", "zh-CN,zh-Hans;q=0.9")
            .build()
        return probeClient.executeCancellable(req) { resp ->
            if (!resp.isSuccessful) return@executeCancellable null
            val body = resp.body?.string() ?: return@executeCancellable null
            val obj = try { JSONObject(body) } catch (_: Exception) { return@executeCancellable null }
            val data = obj.optJSONObject("data") ?: return@executeCancellable null
            data.optString("img_host").trim().takeIf { it.isNotEmpty() }
                ?.let { Lines.noteSettingImgHost(it) }
            data.optString("jm3_version").trim().takeIf { it.isNotEmpty() }
        }
    }

    /** Signed GET; returns decrypted `data` as JSONObject (or throws). */
    suspend fun call(
        path: String,
        params: Map<String, String> = emptyMap(),
        preferSingleHost: Boolean = false,
    ): JSONObject = request("GET", path, params, null, preferSingleHost = preferSingleHost)

    /** Signed form POST. [retryable] is only for idempotent endpoints
     *  (login, daily check-in): re-sending them after a lost response is a
     *  no-op server-side. Toggle-style POSTs (favorite) must stay
     *  single-attempt — a blind retry could execute the operation twice. */
    suspend fun callForm(path: String, form: Map<String, String>, retryable: Boolean = false): JSONObject =
        request("POST", path, emptyMap(), form, retryable = retryable)

    /** Signed GET for endpoints whose decrypted `data` is a bare JSON array
     *  (promote / latest / random_recommend — shapes verified live 2026-11-02). */
    suspend fun callArray(
        path: String,
        params: Map<String, String> = emptyMap(),
        preferSingleHost: Boolean = false,
    ): JSONArray {
        val d = requestData("GET", path, params, null,
            preferSingleHost = preferSingleHost,
            validator = { it is JSONArray })
        return d as? JSONArray ?: JSONArray()
    }

    private suspend fun request(
        method: String,
        path: String,
        params: Map<String, String>,
        form: Map<String, String>?,
        retryable: Boolean = false,
        preferSingleHost: Boolean = false,
        validator: ((Any) -> Boolean)? = null,
    ): JSONObject {
        val d = requestData(method, path, params, form, retryable, preferSingleHost, validator)
        return d as? JSONObject ?: throw ApiException("响应数据格式异常")
    }

    private suspend fun requestData(
        method: String,
        path: String,
        params: Map<String, String>,
        form: Map<String, String>?,
        retryable: Boolean = false,
        preferSingleHost: Boolean = false,
        validator: ((Any) -> Boolean)? = null,
    ): Any {
        bootstrap()
        val hosts = Lines.orderedApiHosts()
        if (hosts.isEmpty()) throw ApiException("没有可用 API 线路")
        if (method == "POST") return postSerial(hosts, path, form, retryable)
        if (hosts.size == 1) {
            val res = executeOnce("GET", path, params, null, host = hosts[0])
            if (validator != null && !validator(res)) throw ApiException("线路返回空内容")
            recordApiWinner(hosts[0]); return res
        }
        val hasManual = Lines.apiManual.isNotEmpty() && hosts.contains(Lines.apiManual)
        val hasPinned = preferSingleHost && Lines.preferredApi.isNotEmpty() &&
            hosts.contains(Lines.preferredApi)
        if (hasManual || hasPinned) {
            val primary = hosts.first()
            try {
                val res = executeOnce("GET", path, params, null, host = primary)
                if (validator != null && !validator(res)) throw ApiException("线路返回空内容")
                recordApiWinner(primary); return res
            } catch (e: CancellationException) { throw e }
            catch (primaryErr: Throwable) {
                return try { raceGet(hosts.drop(1), path, params, validator) }
                catch (raceErr: Throwable) {
                    if (primaryErr is ApiException && primaryErr.isBusinessError &&
                        !(raceErr is ApiException && raceErr.isBusinessError)) throw primaryErr
                    throw raceErr
                }
            }
        }
        return raceGet(hosts, path, params, validator)
    }

    /** GET 全线并发竞速（各线各自签名）：首个通过 validator 的胜出并取消其余；
     *  业务/鉴权错误不取消其他线，全部失败时优先抛出。 */
    private suspend fun raceGet(
        hosts: List<String>, path: String,
        params: Map<String, String>, validator: ((Any) -> Boolean)? = null,
    ): Any {
        if (hosts.isEmpty()) throw ApiException("没有可用 API 线路")
        if (hosts.size == 1) {
            val res = executeOnce("GET", path, params, null, host = hosts[0])
            if (validator != null && !validator(res)) throw ApiException("线路返回空内容")
            recordApiWinner(hosts[0]); return res
        }
        return coroutineScope {
            val winner = CompletableDeferred<Pair<String, Any>?>()
            val remaining = AtomicInteger(hosts.size)
            val businessErr = AtomicReference<ApiException?>(null)
            val lastErr = AtomicReference<Throwable?>(null)
            val jobs = hosts.map { host ->
                launch(Dispatchers.IO) {
                    try {
                        val res = executeOnce("GET", path, params, null, host = host)
                        if (validator != null && !validator(res))
                            throw ApiException("线路返回空内容")
                        if (winner.complete(host to res)) recordApiWinner(host)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Throwable) {
                        if (e is ApiException && e.isBusinessError)
                            businessErr.compareAndSet(null, e)
                        else lastErr.set(e)
                        if (remaining.decrementAndGet() == 0) winner.complete(null)
                    }
                }
            }
            val won = winner.await()
            jobs.forEach { it.cancel() }
            if (won != null) return@coroutineScope won.second
            businessErr.get()?.let { throw it }
            val err = lastErr.get()
            if (err is ApiException && !err.message.isNullOrBlank()) throw err
            throw ApiException("网络连接失败，请检查网络后重试")
        }
    }

    /** POST 串行：可重试（登录、签到）按序试全部线路；开关类只发一次。 */
    private suspend fun postSerial(
        hosts: List<String>, path: String,
        form: Map<String, String>?, retryable: Boolean,
    ): Any {
        val targets = if (retryable) hosts else listOf(hosts.first())
        var lastError: Throwable? = null
        for (host in targets) {
            try {
                val res = executeOnce("POST", path, emptyMap(), form, host = host)
                recordApiWinner(host); return res
            } catch (e: CancellationException) { throw e }
            catch (e: Throwable) {
                if (e is ApiException && e.isBusinessError) throw e
                lastError = e
            }
        }
        if (lastError is ApiException && !lastError.message.isNullOrBlank()) throw lastError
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
            .header("User-Agent", WEB_UA)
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
                val rawMsg = env.optString("errorMsg").trim()
                val isBiz = errCode == 401 || (rawMsg.isNotEmpty() && code in 1..499 &&
                    code != 200 && code != 403 && code != 408 && code != 429)
                throw ApiException(rawMsg.ifEmpty { "请求失败 ($errCode)" }, errCode,
                    isBusinessError = isBiz)
            }
            val data = env.opt("data")
            if (data == null || data == JSONObject.NULL) throw ApiException("响应无数据")
            when (data) {
                is JSONObject -> data
                is JSONArray -> data
                is String -> {
                    val trimmed = data.trim()
                    if (trimmed.isEmpty()) throw ApiException("响应数据为空")
                    val text = try { decrypt(trimmed, token).trim() }
                        catch (_: Exception) { throw ApiException("响应解密失败") }
                    if (text.isEmpty()) throw ApiException("解密数据为空")
                    try {
                        if (text.startsWith("[")) JSONArray(text) else JSONObject(text)
                    } catch (_: Exception) { throw ApiException("解密结果非 JSON") }
                }
                else -> throw ApiException("响应数据格式异常")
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

    suspend fun latest(page: Int, preferSingleHost: Boolean = false): List<Album> =
        parseAlbums(callArray("latest", mapOf("page" to page.toString()),
            preferSingleHost = preferSingleHost))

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

    /** Ranking: empty-list lines don't win the race; if every line agrees
     *  empty, return the valid empty page. */
    suspend fun ranking(orderParam: String, page: Int): RankingPage {
        val params = mapOf("c" to "", "o" to orderParam, "page" to page.toString(), "order" to "")
        val emptyFallback = AtomicReference<RankingPage?>(null)
        return try {
            val d = request("GET", "categories/filter", params, null, validator = { raw ->
                val obj = raw as? JSONObject ?: return@request false
                val parsed = RankingPage(obj.optInt("total"),
                    parseAlbums(obj.optJSONArray("content")))
                if (parsed.items.isNotEmpty()) true
                else { emptyFallback.compareAndSet(null, parsed); false }
            })
            RankingPage(d.optInt("total"), parseAlbums(d.optJSONArray("content")))
        } catch (e: ApiException) {
            if (!e.isBusinessError) emptyFallback.get()?.let { return it }
            throw e
        }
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
            val items = try { latest(p, preferSingleHost = p > start) } catch (e: Exception) { break }
            for (a in items) if (seen.add(a.id)) pool.add(a)
        }
        if (pool.isEmpty()) return randomRecommend()
        return pool.shuffled().take(36)
    }

    suspend fun album(id: String, preferSingleHost: Boolean = false): JSONObject =
        call("album", mapOf("id" to id), preferSingleHost = preferSingleHost)

    private fun isReadableChapter(d: JSONObject): Boolean {
        val arr = d.optJSONArray("images") ?: return false
        if (arr.length() == 0) return false
        for (i in 0 until arr.length()) if (arr.optString(i).isBlank()) return false
        return true
    }

    /** 章节在竞速阶段校验 images 非空无空项，空列表线路不算赢家。 */
    suspend fun chapter(id: String, preferSingleHost: Boolean = false): JSONObject {
        val sawEmpty = AtomicReference(false)
        return try {
            request("GET", "chapter", mapOf("id" to id), null,
                preferSingleHost = preferSingleHost,
                validator = { raw ->
                    val obj = raw as? JSONObject ?: return@request false
                    if (isReadableChapter(obj)) true
                    else { sawEmpty.set(true); false }
                })
        } catch (e: ApiException) {
            if (sawEmpty.get() && !e.isBusinessError)
                throw ApiException("章节图片列表暂不可用，请重试或切换线路")
            throw e
        }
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

    suspend fun favorites(
        page: Int, folderId: String = "0", preferSingleHost: Boolean = false,
    ): Triple<Int, List<Album>, List<Folder>> {
        val d = call("favorite", mapOf("page" to page.toString(), "folder_id" to folderId),
            preferSingleHost = preferSingleHost)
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
                        else favorites(page, folder.fid, preferSingleHost = true)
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

    /** 校验图片魔数且 BitmapFactory 能解析宽高，拦截页/HTML 以 200 胜出
     *  污染图片线路优先级；无效图 statusCode=0 触发熔断。 */
    fun isValidImageBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        fun u(i: Int) = bytes[i].toInt() and 0xFF
        val magicOk = when {
            u(0) == 0xFF && u(1) == 0xD8 && u(2) == 0xFF -> true
            u(0) == 0x89 && u(1) == 0x50 && u(2) == 0x4E && u(3) == 0x47 -> true
            u(0) == 0x47 && u(1) == 0x49 && u(2) == 0x46 && u(3) == 0x38 -> true
            u(0) == 0x52 && u(1) == 0x49 && u(2) == 0x46 && u(3) == 0x46 &&
                u(8) == 0x57 && u(9) == 0x45 && u(10) == 0x42 && u(11) == 0x50 -> true
            else -> false
        }
        if (!magicOk) return false
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            opts.outWidth > 0 && opts.outHeight > 0
        } catch (_: Throwable) { false }
    }

    private suspend fun fetchValidImageBytes(url: String): ByteArray {
        val bytes = fetchBytes(url, fast = true)
        if (!isValidImageBytes(bytes)) throw ApiException("图片内容异常", 0)
        return bytes
    }

    /** 单页总预算内分波竞速：预算按波均分（阅读 18s / 3 波 ≈ 每波 6s），
     *  每波并行拉起多个节点，波预算耗尽就取消整波换下一波——黑洞节点
     *  最多吃掉一波预算，13 个节点在总时限内全部可达，不再像旧版
     *  「每波 3 个 + 单请求 12s 上限」那样 18s 只碰得到前 6 个。
     *  首波首位节点 1.5s 对冲：健康时 0 多余请求，慢/失败时才拉起
     *  本波其余节点。失败或波内超时的节点短时熔断沉底。
     *  下载传更大的 budgetMs：每波预算随之放宽，慢节点有更久机会。 */
    suspend fun fetchPhoto(chapterId: String, file: String,
                           budgetMs: Long = 18_000L): ByteArray =
        fetchImagePath("media/photos/$chapterId/$file", budgetMs)

    /** 封面同样走图片节点分波竞速与熔断，避免单个失效 imgHost 卡死封面加载。 */
    suspend fun fetchCover(id: String): ByteArray =
        fetchImagePath("media/albums/${id}_3x4.jpg", 18_000L)

    private suspend fun fetchImagePath(path: String, budgetMs: Long): ByteArray {
        val hosts = Lines.orderedImgHosts()
        if (hosts.isEmpty()) throw ApiException("没有可用图片线路")
        // ~6s per wave: 18s reader budget -> 3 waves of 5/5/3 for the
        // 13-host pool; a 45s download budget -> 3 waves of ~15s each
        // (attempts still capped by the image client's 12s call timeout).
        val waveCount = (budgetMs / 6_000L).toInt().coerceIn(1, 3)
        val waveSize = ((hosts.size + waveCount - 1) / waveCount).coerceIn(1, 7)
        val waves = hosts.chunked(waveSize)
        val deadline = System.currentTimeMillis() + budgetMs
        var last: Exception? = null
        for ((index, wave) in waves.withIndex()) {
            val remainingMs = deadline - System.currentTimeMillis()
            if (remainingMs < 1_000L) break
            // Split what is left evenly over the waves still to come, so
            // an early wave that fails fast hands its budget to later
            // waves instead of the total silently shrinking.
            val waveBudgetMs = remainingMs / (waves.size - index)
            val hedgeFirst = index == 0 && wave.size > 1 &&
                !Lines.isImgHostCoolingDown(wave.first())
            val result = raceImageWave(path, wave, waveBudgetMs, hedgeFirst)
            if (result.winner != null) {
                Lines.promoteImgHost(result.winner.first)
                return result.winner.second
            }
            if (result.error != null) last = result.error
        }
        throw last ?: ApiException("图片加载超时，请重试")
    }

    private class ImageWaveResult(
        val winner: Pair<String, ByteArray>?,
        val error: Exception?,
    )

    /** Race one wave of hosts under a hard wave budget. On budget
     *  expiry the whole wave is cancelled and its unfinished hosts are
     *  cooled down, so the next page starts past the black holes. */
    private suspend fun raceImageWave(
        path: String,
        wave: List<String>,
        budgetMs: Long,
        hedgeFirst: Boolean,
    ): ImageWaveResult = coroutineScope {
        val winner = CompletableDeferred<Pair<String, ByteArray>?>()
        val remaining = AtomicInteger(wave.size)
        val lastError = AtomicReference<Exception?>(null)
        val unfinished = java.util.Collections.synchronizedSet(wave.toMutableSet())
        val primaryDone = CompletableDeferred<Unit>()
        val jobs = java.util.Collections.synchronizedList(mutableListOf<Job>())

        fun launchAttempt(host: String) {
            jobs += launch(Dispatchers.IO) {
                try {
                    val bytes = fetchValidImageBytes("https://$host/$path")
                    unfinished.remove(host)
                    winner.complete(host to bytes)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    unfinished.remove(host)
                    lastError.set(e)
                    if (shouldCooldownHost(e)) Lines.markImgHostFailed(host)
                    if (remaining.decrementAndGet() == 0) winner.complete(null)
                } finally {
                    if (host == wave.first()) primaryDone.complete(Unit)
                }
            }
        }

        if (hedgeFirst) {
            launchAttempt(wave.first())
            jobs += launch(Dispatchers.IO) {
                // Backups join after 1.5s, or immediately if the
                // primary already failed.
                withTimeoutOrNull(1_500L) { primaryDone.await() }
                if (!winner.isCompleted) wave.drop(1).forEach { launchAttempt(it) }
            }
        } else {
            wave.forEach { launchAttempt(it) }
        }

        val won = try {
            withTimeoutOrNull(budgetMs) { winner.await() }
        } catch (e: CancellationException) {
            // Outer cancellation (reader left / caller gave up): the
            // coroutineScope cancels the attempts; do not cool hosts
            // down for our own abandonment.
            throw e
        }
        if (won == null && !winner.isCompleted) {
            // Wave budget exhausted with attempts still hanging.
            synchronized(unfinished) { unfinished.toList() }
                .forEach { Lines.markImgHostFailed(it) }
            if (lastError.get() == null) {
                lastError.set(ApiException("图片加载超时，请重试"))
            }
        }
        // Cancel losers/hedge launcher: coroutineScope would otherwise
        // wait for hanging attempts to burn their full call timeout.
        synchronized(jobs) { jobs.toList() }.forEach { it.cancel() }
        ImageWaveResult(won, lastError.get())
    }

    /** Raw JSON POST for our own worker endpoints (folder registry). */
    suspend fun postJson(url: String, json: String): String? = withContext(Dispatchers.IO) {
        try {
            val body = json.toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url(url).post(body).build()
            client.newCall(req).execute().use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
        } catch (e: Exception) { null }
    }

    /** Milliseconds for an unsigned /setting round trip, or null. */
    suspend fun probeApiHost(host: String): Long? {
        val t0 = System.nanoTime()
        return try {
            if (fetchVersion(host) != null) (System.nanoTime() - t0) / 1_000_000 else null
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
