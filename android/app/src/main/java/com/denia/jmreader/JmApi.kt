package com.denia.jmreader

import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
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
import java.util.concurrent.ConcurrentHashMap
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
    /** Independent client: sharing the API client's Dispatcher capped
     *  image calls at 5 per host across every page + preload, so page
     *  images queued behind each other and timed out in the queue. */
    val imgClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 16 })
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()
    @Volatile private var versionBootstrapped = false

    /** Detached scope for race attempts: a child stuck in un-cancellable
     *  DNS must never hold the caller past its budget, so attempts are
     *  cancelled but never awaited by the racing function. */
    private val raceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Last network stage, shown on the chapter loading screen so a
     *  screenshot alone says where a load is stuck. */
    @Volatile var stageText: String = "准备中"
        private set

    private fun setStage(s: String) { stageText = s }

    private fun hostLabel(host: String): String =
        host.removePrefix("www.").split(".").takeLast(2).joinToString(".")

    private fun resultLabel(e: Throwable): String = when {
        e is ApiException && e.isBusinessError -> "业务错误"
        e is ApiException && (e.message?.contains("空") == true) -> "空内容"
        e is ApiException && e.statusCode > 0 -> "HTTP${e.statusCode}"
        e is ApiException && (e.message?.contains("超时") == true) -> "超时"
        e is java.net.UnknownHostException -> "DNS失败"
        e is IOException -> "网络错误"
        else -> "失败"
    }

    private fun lineSummary(hosts: List<String>, results: Map<String, String>): String =
        hosts.take(8).joinToString("、") { "${hostLabel(it)}:${results[it] ?: "超时"}" }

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
        setStage("探线路")
        val hosts = Lines.orderedApiHosts()
        if (hosts.isEmpty()) { versionBootstrapped = true; return }
        val found = run {
            val winner = CompletableDeferred<String?>()
            val remaining = AtomicInteger(hosts.size)
            val jobs = hosts.map { host ->
                raceScope.launch {
                    try {
                        val v = try { fetchVersion(host) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Throwable) { null }
                        if (v != null) winner.complete(v)
                    } finally {
                        if (remaining.decrementAndGet() == 0) winner.complete(null)
                    }
                }
            }
            // Hard cap: a black-holed DNS lookup never fires the OkHttp
            // callback, so winner.await() alone could wait forever.
            val res = try {
                withTimeoutOrNull(15_000L) { winner.await() }
            } finally {
                jobs.forEach { it.cancel() }
            }
            res
        }
        if (!found.isNullOrBlank()) version = found
        versionBootstrapped = true
    }

    private suspend fun fetchVersion(host: String): String? {
        val req = Request.Builder()
            .url("https://$host/setting?app_img_shunt=1&lang=CN")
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
        setStage("请求 $path · ${hosts.size} 条线路")
        if (hosts.size == 1) {
            val res = executeOnce("GET", path, params, null, host = hosts[0])
            if (validator != null && !validator(res)) throw ApiException("线路返回空内容")
            recordApiWinner(hosts[0]); return res
        }
        val winner = CompletableDeferred<Pair<String, Any>?>()
        val remaining = AtomicInteger(hosts.size)
        val businessErr = AtomicReference<ApiException?>(null)
        val lastErr = AtomicReference<Throwable?>(null)
        val results = ConcurrentHashMap<String, String>()
        val jobs = hosts.map { host ->
            raceScope.launch {
                try {
                    val res = executeOnce("GET", path, params, null, host = host)
                    if (validator != null && !validator(res))
                        throw ApiException("线路返回空内容")
                    results[host] = "成功"
                    setStage("请求 $path · ${hostLabel(host)} 已返回")
                    if (winner.complete(host to res)) recordApiWinner(host)
                } catch (e: CancellationException) { throw e }
                catch (e: Throwable) {
                    results[host] = resultLabel(e)
                    setStage("请求 $path · ${hostLabel(host)} ${resultLabel(e)}")
                    if (e is ApiException && e.isBusinessError)
                        businessErr.compareAndSet(null, e)
                    else lastErr.set(e)
                } finally {
                    if (remaining.decrementAndGet() == 0) winner.complete(null)
                }
            }
        }
        // Hard cap in a detached scope: attempts stuck in un-cancellable
        // DNS are cancelled but never awaited, so this always returns
        // within budget (coroutineScope would wait for them forever).
        val won = try {
            withTimeoutOrNull(15_000L) { winner.await() }
        } finally {
            jobs.forEach { it.cancel() }
        }
        if (won != null) return won.second
        val summary = lineSummary(hosts, results)
        businessErr.get()?.let {
            throw ApiException("${it.message} 线路：$summary", it.statusCode, true)
        }
        val err = lastErr.get()
        if (err is ApiException && !err.message.isNullOrBlank())
            throw ApiException("${err.message} 线路：$summary", err.statusCode)
        throw ApiException("请求超时（15秒） 线路：$summary")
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
        setStage("请求 $path · ${hostLabel(host)}")
        val (token, tokenParam) = tokenPair()
        val allParams = mapOf("lang" to "CN") + params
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
        return withTimeoutOrNull(15_000L) {
            httpClient.executeCancellable(builder.build()) { resp ->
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
        } ?: throw ApiException("请求超时（15秒），请检查网络或切换线路")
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

    /** Page file list, tolerant like iOS anyStringList: accepts a JSON
     *  array or a space-separated string, skips null/blank entries
     *  (optString turns JSON null into the literal "null"). */
    fun chapterImages(d: JSONObject): List<String> {
        val out = mutableListOf<String>()
        fun add(raw: String?) {
            val v = raw?.trim()?.trimStart('/') ?: return
            if (v.isNotEmpty() && v != "null") out.add(v)
        }
        val arr = d.optJSONArray("images")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                if (arr.isNull(i)) continue
                add(arr.optString(i))
            }
        } else {
            d.optString("images").split(Regex("\\s+")).forEach { add(it) }
        }
        return out
    }

    private fun isReadableChapter(d: JSONObject): Boolean =
        chapterImages(d).isNotEmpty()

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
            if (sawEmpty.get() && !e.isBusinessError &&
                e.message?.contains("线路：") != true)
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

    /** Member profile; stat fields it carries refresh the cached stats. */
    suspend fun userProfile(userId: String): JSONObject = call("useredit/$userId")

    suspend fun daily(userId: String): JSONObject = call("daily", mapOf("user_id" to userId))
    suspend fun dailyCheck(userId: String, dailyId: String): JSONObject =
        callForm("daily_chk", mapOf("user_id" to userId, "daily_id" to dailyId), retryable = true)

    // ---------- images ----------
    fun coverUrl(id: String) = "https://${Lines.currentImgHost()}/media/albums/${id}_3x4.jpg"
    fun photoUrl(chapterId: String, file: String) = "https://${Lines.currentImgHost()}/media/photos/$chapterId/$file"

    suspend fun fetchBytes(url: String, fast: Boolean = false): ByteArray {
        val b = Request.Builder().url(url)
            .header("User-Agent", WEB_UA)
            .header("Accept", "image/webp,image/apng,image/*,*/*;q=0.8")
        if (fast) {
            // Image CDN paths get the same header shape other clients
            // send; a bare truncated UA can be throttled at the edge.
            b.header("Referer", "https://${Lines.currentImgHost()}/")
                .header("X-Requested-With", "com.JMComic3.app")
        }
        val req = b.build()
        return (if (fast) imgClient else client).executeCancellable(req) { resp ->
            if (!resp.isSuccessful) throw ApiException("图片加载失败 ${resp.code}", resp.code)
            resp.body?.bytes() ?: throw ApiException("图片为空")
        }
    }

    /** 校验图片魔数且 BitmapFactory 能解析宽高，拦截页/HTML 以 200 胜出
     *  污染图片线路优先级；无效图 statusCode=0 触发熔断。 */
    fun isValidImageBytes(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        // Fast-reject HTML/XML/JSON error pages served with 200.
        val first = bytes[0].toInt().toChar()
        if (first == '<' || first == '{' || first == '[') return false
        fun u(i: Int) = bytes[i].toInt() and 0xFF
        // Truncated WebP: RIFF chunk size must fit inside the body,
        // otherwise a cut-off download wins the race and decode fails.
        if (u(0) == 0x52 && u(1) == 0x49 && u(2) == 0x46 && u(3) == 0x46) {
            val riffSize = u(4) or (u(5) shl 8) or (u(6) shl 16) or (u(7) shl 24)
            if (riffSize < 12 || bytes.size < riffSize + 8) return false
        }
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

    /** Hedged multi-host race aligned with iOS: the front host gets a
     *  1.5s head start, then 3 more join WITHOUT cancelling it; when a
     *  whole wave fails the next 3 hosts join. No wave is hard-killed
     *  on a short budget (that cancelled healthy downloads mid-flight
     *  and cooled down every host at once). Only hosts still hanging
     *  >=8s at the total deadline are cooled down. */
    suspend fun fetchPhoto(chapterId: String, file: String,
                           budgetMs: Long = 18_000L): ByteArray =
        fetchImagePath("media/photos/$chapterId/$file", budgetMs)

    /** Same as fetchPhoto but also returns the winning host, and can
     *  exclude one host (decode-failure retry on a different line). */
    suspend fun fetchPhotoWithHost(chapterId: String, file: String,
                                   budgetMs: Long = 18_000L,
                                   excludeHost: String? = null): Pair<String, ByteArray> =
        fetchImagePathWithHost("media/photos/$chapterId/$file", budgetMs, excludeHost)

    /** 封面同样走图片节点竞速与熔断，避免单个失效 imgHost 卡死封面加载。 */
    suspend fun fetchCover(id: String): ByteArray =
        fetchImagePath("media/albums/${id}_3x4.jpg", 18_000L)

    private suspend fun fetchImagePath(path: String, budgetMs: Long): ByteArray =
        fetchImagePathWithHost(path, budgetMs, null).second

    private class AttemptResult(
        val host: String,
        val bytes: ByteArray?,
        val error: Exception?,
    )

    private suspend fun fetchImagePathWithHost(
        path: String,
        budgetMs: Long,
        excludeHost: String?,
    ): Pair<String, ByteArray> = supervisorScope {
        val hosts = Lines.orderedImgHosts().filter { it != excludeHost }
        if (hosts.isEmpty()) throw ApiException("没有可用图片线路")
        val deadline = System.currentTimeMillis() + budgetMs
        val events = Channel<AttemptResult>(Channel.UNLIMITED)
        val jobs = mutableMapOf<String, Job>()
        val startedAt = mutableMapOf<String, Long>()
        var launched = 0
        var active = 0
        var lastError: Exception? = null
        var hedgeAt = Long.MAX_VALUE
        var lastLaunchAt = System.currentTimeMillis()

        fun launchAttempt(host: String) {
            launched++
            active++
            startedAt[host] = System.currentTimeMillis()
            lastLaunchAt = System.currentTimeMillis()
            jobs[host] = launch(Dispatchers.IO) {
                try {
                    val bytes = fetchValidImageBytes("https://$host/$path")
                    events.trySend(AttemptResult(host, bytes, null))
                } catch (e: CancellationException) {
                    // Race already decided or caller left; stay silent.
                } catch (e: Exception) {
                    events.trySend(AttemptResult(host, null, e))
                }
            }
        }
        fun launchWave(count: Int) {
            var n = 0
            while (n < count && launched < hosts.size) {
                launchAttempt(hosts[launched])
                n++
            }
        }

        try {
            launchAttempt(hosts[0])
            if (hosts.size > 1 && !Lines.isImgHostCoolingDown(hosts[0])) {
                hedgeAt = System.currentTimeMillis() + 1_500L
            } else if (hosts.size > 1) {
                launchWave(3)
            }
            while (true) {
                val now = System.currentTimeMillis()
                val remainingMs = deadline - now
                if (remainingMs <= 0) break
                // Wake up for the hedge point, or when the running wave
                // has been stalling for 6s with hosts still untried.
                var waitMs = remainingMs
                if (hedgeAt != Long.MAX_VALUE) waitMs = minOf(waitMs, (hedgeAt - now).coerceAtLeast(0L))
                if (launched < hosts.size && active > 0) {
                    waitMs = minOf(waitMs, (lastLaunchAt + 6_000L - now).coerceAtLeast(0L))
                }
                val result = if (waitMs <= 0L) null
                    else withTimeoutOrNull(waitMs) { events.receive() }
                if (result == null) {
                    val t = System.currentTimeMillis()
                    when {
                        hedgeAt != Long.MAX_VALUE && t >= hedgeAt -> {
                            hedgeAt = Long.MAX_VALUE
                            launchWave(3)
                        }
                        launched < hosts.size && active > 0 &&
                            t - lastLaunchAt >= 6_000L && t < deadline -> launchWave(3)
                        else -> break
                    }
                    continue
                }
                active--
                jobs.remove(result.host)
                if (result.bytes != null) {
                    Lines.promoteImgHost(result.host)
                    jobs.values.forEach { it.cancel() }
                    return@supervisorScope result.host to result.bytes
                }
                val e = result.error
                if (e != null) {
                    lastError = e
                    if (shouldCooldownHost(e)) Lines.markImgHostFailed(result.host)
                }
                if (active == 0) {
                    hedgeAt = Long.MAX_VALUE
                    if (launched >= hosts.size) break
                    launchWave(3)
                }
            }
            // Budget exhausted: only cool down hosts that have been
            // hanging a long time, not ones just launched.
            val now = System.currentTimeMillis()
            for ((host, job) in jobs) {
                if (job.isActive && now - (startedAt[host] ?: now) >= 8_000L) {
                    Lines.markImgHostFailed(host)
                }
            }
            throw lastError ?: ApiException("图片加载超时，请重试")
        } finally {
            jobs.values.forEach { it.cancel() }
            events.close()
        }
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
