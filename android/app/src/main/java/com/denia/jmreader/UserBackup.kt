package com.denia.jmreader

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** User-facing backup & restore — the Android port of the iOS build-87
 *  UserBackup, writing the SAME JMReader-backup.json format (format 1)
 *  so a file exported on one platform restores on the other.
 *
 *  The file carries LOCAL data only: local favorites + dates, reading
 *  progress (which doubles as the watch history), search history,
 *  blocklists, reading stats, app settings + line choices, and
 *  local-book reading positions. It never contains the account
 *  credentials, book files, or downloaded chapter images. */
object UserBackup {
    const val FILE_NAME = "JMReader-backup.json"

    class BackupException(message: String) : Exception(message)

    class Parsed(val root: JSONObject) {
        val createdAtSec: Double get() = root.optDouble("createdAt", 0.0)
        val favCount: Int get() = root.optJSONArray("favorites")?.length() ?: 0
        val progressCount: Int get() = root.optJSONObject("progress")?.length() ?: 0
    }

    fun collect(appVersion: String, library: LibraryStore, history: HistoryStore): JSONObject {
        val root = JSONObject()
        root.put("format", 1)
        root.put("appVersion", appVersion)
        root.put("createdAt", System.currentTimeMillis() / 1000.0)
        val favs = JSONArray()
        for (a in library.localFavorites()) {
            favs.put(JSONObject()
                .put("id", a.id).put("name", a.name).put("author", a.author)
                .put("categoryTitle", a.categoryTitle))
        }
        root.put("favorites", favs)
        val dates = JSONObject()
        for ((id, ms) in library.favDatesSnapshot()) dates.put(id, ms / 1000.0)
        root.put("favDates", dates)
        // iOS progress entries: chapter name is not tracked on Android
        // ("" placeholder), the album title rides in albumName.
        val prog = JSONObject()
        for (e in ReadHistory.entries) {
            val o = JSONObject()
                .put("chapterId", e.chapterId)
                .put("chapterName", "")
                .put("page", e.page)
                .put("updatedAt", e.ts / 1000.0)
            if (e.title.isNotEmpty()) o.put("albumName", e.title)
            prog.put(e.albumId, o)
        }
        root.put("progress", prog)
        root.put("searchHistory", JSONArray(history.queries()))
        root.put("blockedTags", JSONArray(BlockTags.blockedTags))
        root.put("blockedAuthors", JSONArray(BlockTags.blockedAuthors))
        val rs = ReadingStats.backupData()
        val ep = JSONObject()
        for ((k, v) in rs.episodePages) ep.put(k, v)
        root.put("readingStats", JSONObject()
            .put("albums", JSONArray(rs.albums.toList()))
            .put("chapters", JSONArray(rs.chapters.toList()))
            .put("pages", rs.pages).put("seconds", rs.seconds)
            .put("episodePages", ep))
        // iOS local-book entries are {page, chapter, npage, ts(seconds)};
        // Android tracks a single position, exported as page + ts.
        val lbp = JSONObject()
        for ((id, e) in LocalBooks.backupProgress()) {
            lbp.put(id, JSONObject().put("page", e.first).put("ts", (e.second / 1000).toInt()))
        }
        root.put("localBookProgress", lbp)
        val s = JSONObject()
        s.put("gridColumns", 4) // no grid-columns setting on Android; iOS default
        s.put("autoCheckIn", Settings.autoCheckIn)
        s.put("recommendMode", if (Settings.recommendForYou) "foryou" else "standard")
        s.put("favSortNewest", Settings.favSortNewest)
        s.put("readerMode", Settings.readerMode)
        s.put("readerRTL", Settings.readerRtl)
        s.put("downloadedReaderMode", Settings.downloadedReaderMode)
        s.put("downloadedReaderRTL", Settings.downloadedReaderRtl)
        s.put("novelFontSize", Settings.novelFontSize.toDouble())
        s.put("novelMode", Settings.novelMode)
        if (Lines.apiManual.isNotEmpty()) s.put("manualAPIHost", Lines.apiManual)
        if (Lines.imgManual.isNotEmpty()) s.put("manualIMGHost", Lines.imgManual)
        root.put("settings", s)
        return root
    }

    fun encode(root: JSONObject): String = root.toString(2)

    fun decode(text: String): Parsed {
        val root = try { JSONObject(text) }
            catch (e: Exception) { throw BackupException("这不是有效的 JM Reader 备份文件") }
        if (!root.has("format") || root.optInt("format", -1) != 1) {
            throw BackupException("这不是有效的 JM Reader 备份文件")
        }
        return Parsed(root)
    }

    /** Restore semantics (identical to iOS): favorites union (newer date
     *  wins), progress keeps the newer entry per album, local-book
     *  positions merge by timestamp; search history, blocklists, reading
     *  stats and settings are overwritten. */
    fun apply(p: Parsed, library: LibraryStore, history: HistoryStore) {
        val root = p.root
        val favs = mutableListOf<JmApi.Album>()
        root.optJSONArray("favorites")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isEmpty()) continue
                favs.add(JmApi.Album(id, o.optString("name"), o.optString("author"),
                    emptyList(), "", "", o.optString("categoryTitle")))
            }
        }
        val dates = mutableMapOf<String, Long>()
        root.optJSONObject("favDates")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                dates[k] = (obj.optDouble(k, 0.0) * 1000).toLong()
            }
        }
        library.restoreFromBackup(favs, dates)

        val entries = mutableListOf<ReadHistory.Entry>()
        root.optJSONObject("progress")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val o = obj.optJSONObject(k) ?: continue
                entries.add(ReadHistory.Entry(k, o.optString("albumName"), o.optString("chapterId"),
                    o.optInt("page"), (o.optDouble("updatedAt", 0.0) * 1000).toLong()))
            }
        }
        ReadHistory.restoreMerged(entries)

        root.optJSONArray("searchHistory")?.let { arr ->
            history.restore((0 until arr.length()).map { arr.optString(it) })
        }

        BlockTags.restoreBlocked(strList(root.optJSONArray("blockedTags")),
            strList(root.optJSONArray("blockedAuthors")))

        root.optJSONObject("readingStats")?.let { o ->
            val ep = mutableMapOf<String, Int>()
            o.optJSONObject("episodePages")?.let { eobj ->
                val keys = eobj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    ep[k] = eobj.optInt(k)
                }
            }
            ReadingStats.restoreFromBackup(ReadingStats.BackupData(
                strList(o.optJSONArray("albums")).toSet(),
                strList(o.optJSONArray("chapters")).toSet(),
                o.optInt("pages"), o.optInt("seconds"), ep))
        }

        val lbp = mutableMapOf<String, Pair<Int, Long>>()
        root.optJSONObject("localBookProgress")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val o = obj.optJSONObject(k) ?: continue
                val pos = if (o.has("page")) o.optInt("page") else o.optInt("npage")
                lbp[k] = pos to (o.optLong("ts", 0) * 1000)
            }
        }
        LocalBooks.restoreProgressMerged(lbp)

        root.optJSONObject("settings")?.let { o ->
            if (o.has("autoCheckIn")) Settings.updateAutoCheckIn(o.optBoolean("autoCheckIn", true))
            if (o.has("favSortNewest")) Settings.updateFavSortNewest(o.optBoolean("favSortNewest", true))
            if (o.has("recommendMode")) Settings.updateRecommendForYou(o.optString("recommendMode") == "foryou")
            if (o.has("readerMode")) Settings.updateReaderMode(o.optString("readerMode", "scroll"))
            if (o.has("readerRTL")) Settings.updateReaderRtl(o.optBoolean("readerRTL", false))
            if (o.has("downloadedReaderMode")) Settings.updateDownloadedReaderMode(o.optString("downloadedReaderMode", "scroll"))
            if (o.has("downloadedReaderRTL")) Settings.updateDownloadedReaderRtl(o.optBoolean("downloadedReaderRTL", false))
            if (o.has("novelMode")) Settings.updateNovelMode(o.optString("novelMode", "scroll"))
            if (o.has("novelFontSize")) Settings.updateNovelFontSize(o.optDouble("novelFontSize", 17.0).toInt())
            Lines.pinApi(if (o.has("manualAPIHost") && !o.isNull("manualAPIHost")) o.optString("manualAPIHost") else "")
            Lines.pinImg(if (o.has("manualIMGHost") && !o.isNull("manualIMGHost")) o.optString("manualIMGHost") else "")
        }
    }

    private fun strList(arr: JSONArray?): List<String> =
        if (arr == null) emptyList() else (0 until arr.length()).map { arr.optString(it) }

    /** File name for an exported backup, stamped with the local date. */
    fun exportFileName(): String =
        "JMReader-backup-" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ".json"
}

// MARK: - WebDAV

/** The user's own WebDAV server. Address and account live in plain
 *  SharedPreferences; the password is AES-GCM encrypted under an
 *  Android Keystore key before it touches prefs — never stored plain
 *  and never inside a backup file. Mirrors the iOS WebDAVConfig. */
object WebDav {
    private var prefs: SharedPreferences? = null
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.getSharedPreferences("jm.webdav", Context.MODE_PRIVATE)
    }

    var baseUrl: String
        get() = prefs?.getString("url", "") ?: ""
        set(v) { prefs?.edit()?.putString("url", v)?.apply() }
    var username: String
        get() = prefs?.getString("username", "") ?: ""
        set(v) { prefs?.edit()?.putString("username", v)?.apply() }
    var password: String
        get() = decryptPassword(prefs?.getString("passEnc", "") ?: "")
        set(v) { prefs?.edit()?.putString("passEnc", encryptPassword(v))?.apply() }

    /** The backup file's URL: the entered address is the server (or a
     *  folder on it); a pasted full file URL ending in .json is used
     *  as-is. */
    fun fileUrl(): String {
        val base = baseUrl.trim()
        if (base.isEmpty() || username.isEmpty()) {
            throw UserBackup.BackupException("先填写 WebDAV 地址和账号")
        }
        if (base.endsWith(".json") && (base.startsWith("http://") || base.startsWith("https://"))) return base
        val u = base.removeSuffix("/") + "/" + UserBackup.FILE_NAME
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            throw UserBackup.BackupException("WebDAV 地址格式不正确")
        }
        return u
    }

    private fun basicAuth(): String =
        "Basic " + Base64.encodeToString("$username:$password".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    suspend fun upload(data: ByteArray) {
        val req = Request.Builder().url(fileUrl())
            .header("Authorization", basicAuth())
            .put(data.toRequestBody("application/json".toMediaType()))
            .build()
        try {
            withContext(Dispatchers.IO) {
                http.newCall(req).execute().use { resp ->
                    when (resp.code) {
                        200, 201, 204 -> Unit
                        401, 403 -> throw UserBackup.BackupException("WebDAV 账号或密码不正确")
                        else -> throw UserBackup.BackupException("WebDAV 服务器返回错误（${resp.code}）")
                    }
                }
            }
        } catch (e: UserBackup.BackupException) { throw e }
        catch (e: Exception) { throw UserBackup.BackupException("网络出错：${e.message ?: "连接失败"}") }
    }

    suspend fun download(): ByteArray {
        val req = Request.Builder().url(fileUrl())
            .header("Authorization", basicAuth())
            .get()
            .build()
        try {
            return withContext(Dispatchers.IO) {
                http.newCall(req).execute().use { resp ->
                    when (resp.code) {
                        200 -> resp.body?.bytes() ?: throw UserBackup.BackupException("服务器上还没有备份文件")
                        401, 403 -> throw UserBackup.BackupException("WebDAV 账号或密码不正确")
                        404 -> throw UserBackup.BackupException("服务器上还没有备份文件")
                        else -> throw UserBackup.BackupException("WebDAV 服务器返回错误（${resp.code}）")
                    }
                }
            }
        } catch (e: UserBackup.BackupException) { throw e }
        catch (e: Exception) { throw UserBackup.BackupException("网络出错：${e.message ?: "连接失败"}") }
    }

    // ----- password at rest: AES-GCM under an Android Keystore key -----

    private const val KEY_ALIAS = "jm_webdav_password"

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build())
        return gen.generateKey()
    }

    private fun encryptPassword(plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            Base64.encodeToString(cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        } catch (e: Exception) { "" }
    }

    private fun decryptPassword(enc: String): String {
        if (enc.isEmpty()) return ""
        return try {
            val raw = Base64.decode(enc, Base64.DEFAULT)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
            String(cipher.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
        } catch (e: Exception) { "" }
    }
}
