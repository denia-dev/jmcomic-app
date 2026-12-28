package com.denia.jmreader

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** API / image host pools (mirror of the iOS LineStore). Pools hold ONLY
 * official JM domains — requests carry the login token, so third-party
 * mirrors never enter. Sources, in order: built-in snapshot; JM's official
 * domain-distribution file (refreshed at most every 6h); our own fallback
 * list, merge-only. A manual pin beats the automatic order. */
object Lines {
    data class Line(val host: String, val name: String)

    // Built-in snapshot synced 2026-12-24 to the official 5 lines plus
    // cdnbtd.cc at the tail (officially retired but fastest on the user's
    // network, kept like the CF fallback list keeps it).
    val BUILTIN_API = listOf(
        Line("www.cdnbtd.net", "线路1"),
        Line("www.cdnutc.cc", "线路2"),
        Line("www.cdngwc.net", "线路3"),
        Line("www.cdngwc.club", "线路4"),
        Line("www.cdnbtd.me", "线路5"),
        Line("www.cdnbtd.cc", "线路6"),
    )
    val BUILTIN_IMG = listOf(
        "cdn-msp.jmdanjonproxy.vip", "cdn-msp2.jmdanjonproxy.vip",
        "cdn-msp.jmdanjonproxy.xyz", "cdn-msp12.jmdanjonproxy.xyz",
        "cdn-msp2.jmapiproxy1.cc", "cdn-msp3.jmapiproxy1.cc", "cdn-msp3.jmapiproxy3.cc",
        "cdn-msp.jmapiproxy1.cc", "cdn-msp.jmapiproxy2.cc", "cdn-msp2.jmapiproxy2.cc",
        "cdn-msp3.jmapiproxy2.cc", "cdn-msp.jmapinodeudzn.net", "cdn-msp3.jmapinodeudzn.net",
    )
    private val DOMAIN_FILE_URLS = listOf(
        "https://rup4a04-c01.tos-ap-southeast-1.bytepluses.com/newsvr-2025.txt",
        "https://rup4a04-c02.tos-cn-hongkong.bytepluses.com/newsvr-2025.txt",
        "https://rup4a04-c03.tos-cn-beijing.bytepluses.com.cn/newsvr-2025.txt",
    )
    private const val FALLBACK_LIST_URL = "https://my-modules.peimingliang8.workers.dev/jm/domains.json"

    private var prefs: SharedPreferences? = null
    var apiPool by mutableStateOf(BUILTIN_API)
        private set
    var imgPool by mutableStateOf(BUILTIN_IMG)
        private set
    var apiManual by mutableStateOf("")
        private set
    var imgManual by mutableStateOf("")
        private set
    var lastRefresh by mutableLongStateOf(0L)
        private set
    @Volatile var preferredApi: String = ""

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.getSharedPreferences("jm.lines", Context.MODE_PRIVATE)
        prefs = p
        try {
            val arr = JSONArray(p.getString("apiPool", "[]") ?: "[]")
            val lines = (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val h = o.optString("host")
                if (!isValidHost(h)) null else Line(h, o.optString("name", h))
            }
            if (lines.isNotEmpty()) {
                // Merge-only: a persisted pool from an older build must
                // still pick up newly synced built-in lines.
                val missing = BUILTIN_API.filter { b -> lines.none { it.host == b.host } }
                apiPool = lines + missing
            }
        } catch (e: Exception) {}
        try {
            val arr = JSONArray(p.getString("imgPool", "[]") ?: "[]")
            val hosts = (0 until arr.length()).map { arr.optString(it) }.filter { isValidHost(it) }
            if (hosts.isNotEmpty()) {
                // Merge-only, new built-in hosts first: a persisted pool
                // from an older build must pick up newly synced hosts
                // without waiting for a successful refresh.
                val missing = BUILTIN_IMG.filter { !hosts.contains(it) }
                imgPool = missing + hosts
            }
        } catch (e: Exception) {}
        apiManual = p.getString("apiManual", "") ?: ""
        imgManual = p.getString("imgManual", "") ?: ""
        lastRefresh = p.getLong("lastRefresh", 0L)
    }

    /** A plausible public host name: dot-separated labels of letters,
     *  digits and inner hyphens, alphabetic final label. Anything else
     *  (URLs, paths, IPs, whitespace, control characters) is rejected so
     *  a malformed remote list can never enter the pools. */
    fun isValidHost(host: String): Boolean {
        if (host.length !in 4..253 || host != host.lowercase()) return false
        val labels = host.split('.')
        if (labels.size < 2) return false
        if (labels.any { it.isEmpty() || it.length > 63 ||
                it.first() == '-' || it.last() == '-' ||
                it.any { c -> !(c in 'a'..'z' || c in '0'..'9' || c == '-') } }) return false
        val tld = labels.last()
        return tld.length >= 2 && tld.all { it in 'a'..'z' }
    }

    /** Validate a remote host list as a whole: every entry must be a
     *  string host name and the list must stay within a sane size.
     *  Returns the cleaned list, or null when the shape is wrong. */
    private fun validHostList(arr: JSONArray?, cap: Int): List<String>? {
        if (arr == null) return emptyList()
        if (arr.length() > cap) return null
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val v = arr.opt(i) as? String ?: return null
            val host = v.trim().lowercase()
            if (!isValidHost(host)) return null
            if (host !in out) out.add(host)
        }
        return out
    }

    private fun persist() {
        val p = prefs ?: return
        val arr = JSONArray()
        apiPool.forEach { arr.put(JSONObject().put("host", it.host).put("name", it.name)) }
        p.edit()
            .putString("apiPool", arr.toString())
            .putString("imgPool", JSONArray(imgPool).toString())
            .putString("apiManual", apiManual)
            .putString("imgManual", imgManual)
            .putLong("lastRefresh", lastRefresh)
            .apply()
    }

    fun orderedApiHosts(): List<String> {
        val hosts = apiPool.map { it.host }
        val out = mutableListOf<String>()
        if (apiManual.isNotEmpty() && hosts.contains(apiManual)) out.add(apiManual)
        if (preferredApi.isNotEmpty() && hosts.contains(preferredApi) && !out.contains(preferredApi)) out.add(preferredApi)
        hosts.forEach { if (!out.contains(it)) out.add(it) }
        return out
    }

    // 60 秒短时熔断表：仅对网络超时/断连/5xx 生效，404 不会误伤健康节点
    private val badImgUntil = ConcurrentHashMap<String, Long>()
    private const val IMG_COOLDOWN_MS = 60_000L

    fun markImgHostFailed(host: String) {
        if (host == imgManual) return
        badImgUntil[host] = System.currentTimeMillis() + IMG_COOLDOWN_MS
    }

    fun isImgHostCoolingDown(host: String): Boolean {
        val until = badImgUntil[host] ?: return false
        if (System.currentTimeMillis() >= until) {
            badImgUntil.remove(host)
            return false
        }
        return true
    }

    @Synchronized
    fun orderedImgHosts(): List<String> {
        val base = if (imgManual.isEmpty() || !imgPool.contains(imgManual)) {
            imgPool
        } else {
            listOf(imgManual) + imgPool.filter { it != imgManual }
        }
        val now = System.currentTimeMillis()
        val healthy = mutableListOf<String>()
        val cooled = mutableListOf<String>()
        for (h in base) {
            val until = badImgUntil[h]
            if (h != imgManual && until != null && until > now) cooled.add(h)
            else healthy.add(h)
        }
        return healthy + cooled
    }

    fun currentImgHost(): String = orderedImgHosts().firstOrNull() ?: BUILTIN_IMG[0]

    fun pinApi(host: String) {
        apiManual = host
        preferredApi = ""
        persist()
    }

    fun pinImg(host: String) {
        imgManual = host
        persist()
        JmApi.imgHost = currentImgHost()
    }

    /** A host that just served an image moves to the front of the pool, so
     *  one unreachable front host stops breaking every image. A manual pin
     *  is the user's own choice and is left alone. */
    @Synchronized
    fun promoteImgHost(host: String) {
        badImgUntil.remove(host)
        if (imgManual.isNotEmpty() || !imgPool.contains(host)) return
        if (imgPool.firstOrNull() == host) { JmApi.imgHost = host; return }
        imgPool = listOf(host) + imgPool.filter { it != host }
        persist()
        JmApi.imgHost = currentImgHost()
    }

    /** /setting 返回的域名追加到尾部，避免把不通的新域名顶到第 1 位。 */
    @Synchronized
    fun noteSettingImgHost(host: String) {
        val h = host.removePrefix("https://").removePrefix("http://").trimEnd('/')
        if (h.isEmpty() || imgPool.contains(h)) return
        imgPool = if (imgPool.isEmpty()) listOf(h) else imgPool + h
        persist()
        if (imgManual.isEmpty()) JmApi.imgHost = currentImgHost()
    }

    /** 仅在自动模式按测速结果重排；手动固定模式下保持用户列表顺序不动。 */
    @Synchronized
    fun reorderApiByLatency(latencies: Map<String, Long?>) {
        if (apiManual.isNotEmpty()) return
        apiPool = apiPool.sortedBy { latencies[it.host] ?: Long.MAX_VALUE }
        val fastest = apiPool.firstOrNull { latencies[it.host] != null }?.host
        if (fastest != null) {
            preferredApi = fastest
            JmApi.apiHost = fastest
        }
        persist()
    }

    @Synchronized
    fun reorderImgByLatency(latencies: Map<String, Long?>) {
        latencies.forEach { (h, ms) ->
            if (ms != null) badImgUntil.remove(h) else markImgHostFailed(h)
        }
        if (imgManual.isNotEmpty()) return
        imgPool = imgPool.sortedBy { latencies[it] ?: Long.MAX_VALUE }
        persist()
        JmApi.imgHost = currentImgHost()
    }

    /** Refresh pools from the official domain file; the fallback list only
     * ever adds hosts. Throttled to once per 6 hours unless forced. */
    suspend fun refresh(force: Boolean): Boolean {
        if (!force && System.currentTimeMillis() - lastRefresh < 6 * 3600 * 1000L) return false
        var changed = false
        var officialOk = false
        for (url in DOMAIN_FILE_URLS) {
            try {
                val text = String(JmApi.fetchBytes(url), Charsets.UTF_8)
                val lines = JmApi.decryptDomainFile(text)
                    ?.filter { isValidHost(it.first) }
                    ?.map { it.first to it.second.filter { c -> !c.isISOControl() }.take(32) }
                if (!lines.isNullOrEmpty()) {
                    val freshMap = lines.associate { it.first to Line(it.first, it.second) }
                    // 保留当前池中仍有效的线路顺序（不冲掉测速结果），新增线路追加到尾部
                    val kept = apiPool.mapNotNull { freshMap[it.host] }
                    val added = lines.filter { l -> kept.none { it.host == l.first } }
                        .map { Line(it.first, it.second) }
                    apiPool = kept + added
                    changed = true
                    officialOk = true
                    break
                }
            } catch (e: Exception) { /* try the next mirror */ }
        }
        var fallbackOk = false
        try {
            val obj = JSONObject(String(JmApi.fetchBytes(FALLBACK_LIST_URL), Charsets.UTF_8))
            // Validate the whole payload before touching the pools: a
            // malformed list keeps the cached pools exactly as they are.
            fun hostField(primary: String, legacy: String, cap: Int): List<String>? {
                val name = when {
                    obj.has(primary) && !obj.isNull(primary) -> primary
                    obj.has(legacy) && !obj.isNull(legacy) -> legacy
                    else -> return emptyList()
                }
                // Present but not an array: malformed, reject the payload.
                val arr = obj.optJSONArray(name) ?: return null
                return validHostList(arr, cap)
            }
            val apiHosts = hostField("api", "api_hosts", 64)
            val imgHosts = hostField("img", "img_hosts", 128)
            if (apiHosts != null && imgHosts != null) {
                fallbackOk = true
                val extra = apiHosts.filter { h -> apiPool.none { it.host == h } }
                if (extra.isNotEmpty()) {
                    // Official file already replaced the pool: extras are
                    // retired lines, keep them at the tail. Without it the
                    // extras are the newest known lines, try them first.
                    apiPool = if (officialOk) apiPool + extra.map { Line(it, it) }
                              else extra.map { Line(it, it) } + apiPool
                    changed = true
                }
                val extraImg = imgHosts.filter { !imgPool.contains(it) }
                // 新域名追加到尾部，不冲掉已测速/已提权的可用线路
                if (extraImg.isNotEmpty()) { imgPool = imgPool + extraImg; changed = true }
            }
        } catch (e: Exception) {}
        // Only a successful refresh starts the 6h throttle; a failed one
        // retries on the next launch instead of locking in a stale pool.
        if (officialOk || fallbackOk) lastRefresh = System.currentTimeMillis()
        persist()
        if (imgManual.isEmpty()) JmApi.imgHost = currentImgHost()
        return changed
    }
}
