package com.denia.jmreader

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.MediaStore
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

val Pink = Color(0xFFFF2E88)
val Blue = Color(0xFF0091FF)

@Composable
fun JmTheme(content: @Composable () -> Unit) {
    // User-selectable appearance (settings): follow system / light / dark.
    val dark = when (Settings.themeMode) {
        "light" -> false
        "dark" -> true
        else -> isSystemInDarkTheme()
    }
    val scheme = if (dark) darkColorScheme(
        primary = Pink, secondary = Blue,
        background = Color(0xFF0E0E12), surface = Color(0xFF17171D), surfaceVariant = Color(0xFF22222A),
        outlineVariant = Color(0xFF2A2A33),
        onBackground = Color(0xFFF2F2F7), onSurface = Color(0xFFF2F2F7),
        onSurfaceVariant = Color(0xFFB8B8C4),
    ) else lightColorScheme(
        primary = Pink, secondary = Blue,
        background = Color(0xFFF2F2F7), surface = Color.White, surfaceVariant = Color(0xFFEFEFF4),
        outlineVariant = Color(0xFFE2E2E8),
        onBackground = Color(0xFF1A1A1E), onSurface = Color(0xFF1A1A1E),
        onSurfaceVariant = Color(0xFF6B6B76),
    )
    MaterialTheme(colorScheme = scheme) {
        // MaterialTheme alone does not set the default text color: without
        // this, every Text with no explicit color stays black and vanishes
        // on the dark background (comments title/name/body, card titles…).
        CompositionLocalProvider(LocalContentColor provides scheme.onBackground) {
            content()
        }
    }
}

/** iOS-style glass card: surface fill, hairline border, large radius. */
@Composable
fun IosCard(modifier: Modifier = Modifier, radius: androidx.compose.ui.unit.Dp = 20.dp,
            onClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
    androidx.compose.material3.Surface(
        shape = RoundedCornerShape(radius),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = if (onClick != null) modifier.clickable { onClick() } else modifier,
    ) { content() }
}

// ---------- navigation ----------
sealed interface Dest
data class DetailDest(val id: String) : Dest
data class CommentsDest(val id: String, val title: String) : Dest
/** [startPage] is 1-based; the 最近阅读 rail passes the recorded page
 *  so tapping resumes mid-chapter (iOS ReaderRoute.startPage). */
data class ReaderDest(val chapterId: String, val albumTitle: String, val albumId: String = "",
                      val startPage: Int = 1) : Dest
data class AuthorDest(val name: String) : Dest
data class TagDest(val name: String) : Dest
data class CategoryDest(val slug: String, val name: String) : Dest
data class PdfDest(val path: String) : Dest
data class LocalComicDest(val bookId: String) : Dest
data class LocalNovelDest(val bookId: String) : Dest
object DownloadsDest : Dest
object BlockedTagsDest : Dest
object StorageDest : Dest
object SettingsDest : Dest
object LinesDest : Dest
object BackupDest : Dest
data class WnacgDetailDest(val comic: WnacgComic) : Dest
data class WnacgReaderDest(val comic: WnacgComic, val startPage: Int) : Dest
/** kind: "cate" (arg = cate id) | "tag" (arg = tag path) | "search" (arg = keyword) */
data class WnacgListDest(val title: String, val kind: String, val arg: String) : Dest
data class WnacgUploaderDest(val uid: String, val name: String) : Dest
object WnacgFavouritesDest : Dest
object WnacgHistoryDest : Dest

class Router {
    val stack = mutableStateListOf<Dest>()
    fun push(d: Dest) { stack.add(d) }
    fun pop() { if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) }
}

// ---------- shared bits ----------
/** Cover cache backed by JmApi.fetchCover (1.5s hedged multi-host racing +
 *  cooldown), with in-memory LRU and lightweight disk cache in cacheDir. */
private object CoverCache {
    private val mem = object : LinkedHashMap<String, Bitmap>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>): Boolean = size > 120
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<Bitmap?>>()

    @Synchronized fun get(id: String): Bitmap? = mem[id]
    @Synchronized private fun put(id: String, bmp: Bitmap) { mem[id] = bmp }

    private fun diskFile(context: Context, id: String): File {
        val dir = File(context.cacheDir, "jm_covers").apply { mkdirs() }
        val safe = id.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(dir, "$safe.jpg")
    }

    suspend fun getOrLoad(context: Context, id: String): Bitmap? {
        if (id.isEmpty()) return null
        get(id)?.let { return it }
        val appCtx = context.applicationContext
        val deferred = inFlight.computeIfAbsent(id) {
            scope.async {
                try {
                    val f = diskFile(appCtx, id)
                    val cachedBytes = if (f.isFile && f.length() > 0L) {
                        runCatching { f.readBytes() }.getOrNull()
                    } else null
                    val bytes = cachedBytes ?: JmApi.fetchCover(id).also { raw ->
                        runCatching {
                            val tmp = File(f.parentFile, ".${f.name}.tmp")
                            tmp.writeBytes(raw)
                            if (!tmp.renameTo(f)) {
                                tmp.copyTo(f, overwrite = true)
                                tmp.delete()
                            }
                        }
                    }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bmp != null) put(id, bmp)
                    else if (cachedBytes != null) f.delete()
                    bmp
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                } finally {
                    inFlight.remove(id)
                }
            }
        }
        return deferred.await()
    }
}

@Composable
fun CoverImage(id: String, modifier: Modifier = Modifier, backdrop: Boolean = false) {
    val context = LocalContext.current
    var bmp by remember(id) { mutableStateOf(CoverCache.get(id)) }
    LaunchedEffect(id) {
        if (bmp == null) bmp = CoverCache.getOrLoad(context, id)
    }
    val boxMod = if (backdrop) modifier.blur(24.dp)
        else modifier.aspectRatio(3f / 4f).clip(RoundedCornerShape(10.dp))
    val b = bmp
    if (b != null) {
        Image(
            bitmap = b.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = boxMod
        )
    } else {
        Box(boxMod.background(MaterialTheme.colorScheme.surfaceVariant))
    }
}

/** Pink 「紳士」 capsule badge overlaid on 紳士 covers (iOS build 109
 *  recent-reads / downloads semantics). Caller aligns it in a Box. */
@Composable
fun WnacgBadge(modifier: Modifier = Modifier) {
    androidx.compose.material3.Surface(
        shape = RoundedCornerShape(50), color = Pink, modifier = modifier) {
        Text("紳士", fontSize = 9.sp, color = Color.White,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp))
    }
}

@Composable
fun LoadingBox() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(color = Pink)
    }
}

@Composable
fun ErrorText(msg: String, onRetry: (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(msg, color = MaterialTheme.colorScheme.error)
        if (onRetry != null) {
            TextButton(onClick = onRetry) { Text("重试", color = Pink) }
        }
    }
}

// ---------- downloads (pages staged to disk first, then streamed into a PDF) ----------
object DownloadManager {
    enum class State { RUNNING, PAUSED, DONE, FAILED }
    /** Pipeline stage shown in the task row / notification, so a long
     *  multi-chapter book never sits at 0/0 or full-bar looking stuck. */
    enum class Phase { RESOLVING, DOWNLOADING, ASSEMBLING }
    /** One download job. [album] is set for JM jobs, [wnacg] for 紳士 jobs;
     *  [albumId] is the record id — 紳士 ids carry a "wnacg-" prefix so the
     *  two sources can never collide (iOS build 108 semantics). */
    class Task(
        val album: JmApi.Album?,
        val wnacg: WnacgComic?,
        val category: String,
        state0: State, done0: Int, total0: Int,
        // Restored-from-disk identity (process was killed mid-download):
        // album/wnacg are null then, these carry the record instead.
        restoredId: String = "",
        restoredTitle: String = "",
        restoredSource: String = "",
        restoredCover: String = "",
    ) {
        val albumId: String = wnacg?.let { "wnacg-${it.aid}" } ?: album?.id ?: restoredId
        val title: String = wnacg?.title ?: album?.name ?: restoredTitle
        val source: String = when {
            wnacg != null -> "wnacg"
            album != null -> "jm"
            restoredSource.isNotEmpty() -> restoredSource
            else -> "jm"
        }
        val cover: String = wnacg?.cover ?: restoredCover
        var state by androidx.compose.runtime.mutableStateOf(state0)
        var phase by androidx.compose.runtime.mutableStateOf(Phase.RESOLVING)
        var done by androidx.compose.runtime.mutableIntStateOf(done0)
        var total by androidx.compose.runtime.mutableIntStateOf(total0)
        var error by androidx.compose.runtime.mutableStateOf<String?>(null)
    }
    val tasks = mutableStateListOf<Task>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val META_PREFS = "jm.downloadMeta"
    private const val TASK_PREFS = "jm.downloadTasks"
    private var appContext: Context? = null
    private var restored = false

    /** Human status line for the task row and the foreground-service
     *  notification. done/total always describe the current phase. */
    fun statusText(t: Task): String = when (t.state) {
        State.RUNNING -> when (t.phase) {
            Phase.RESOLVING ->
                if (t.total > 0) "解析章节 ${t.done}/${t.total}" else "解析中…"
            Phase.DOWNLOADING -> "下载中 ${t.done}/${t.total} 页"
            Phase.ASSEMBLING -> "组装 PDF ${t.done}/${t.total} 页"
        }
        State.PAUSED ->
            if (t.done > 0) "已暂停，可继续（已下载 ${t.done} 页）" else "已暂停，可继续"
        State.DONE -> "已完成（也在系统下载/JMReader 里）"
        State.FAILED -> "失败" + (t.error?.let { "：$it" } ?: "")
    }

    /** Call once from MainActivity (and lazily from enqueue): remember the
     *  app context and restore persisted unfinished tasks as PAUSED, so a
     *  download interrupted by process death reappears instead of
     *  vanishing. Staged pages stay on disk; 继续 resumes from them. */
    fun init(context: Context) {
        appContext = context.applicationContext
        if (restored) return
        restored = true
        val raw = context.getSharedPreferences(TASK_PREFS, Context.MODE_PRIVATE)
            .getString("tasks", null) ?: return
        val arr = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("albumId")
            if (id.isEmpty() || taskFor(id) != null) continue
            if (isDownloaded(context, id)) continue
            val stage = File(dir(context), ".staging-$id")
            cleanTempStageFiles(stage)
            val staged = stage.listFiles()?.count {
                it.name.endsWith(".jpg") && isValidStagedJpeg(it)
            } ?: 0
            val failed = o.optString("state") == State.FAILED.name
            val task = Task(null, null, o.optString("category"),
                if (failed) State.FAILED else State.PAUSED, staged, 0,
                restoredId = id,
                restoredTitle = o.optString("title"),
                restoredSource = o.optString("source"),
                restoredCover = o.optString("cover"))
            if (failed) task.error = o.optString("error").takeIf { it.isNotEmpty() }
            tasks.add(task)
        }
        saveTasks()
    }

    /** Persist every unfinished task (DONE rows need no record — the file
     *  itself is the record). Called on every state transition. */
    private fun saveTasks() {
        val ctx = appContext ?: return
        val arr = org.json.JSONArray()
        tasks.filter { it.state != State.DONE }.forEach { t ->
            arr.put(JSONObject()
                .put("albumId", t.albumId)
                .put("title", t.title)
                .put("source", t.source)
                .put("cover", t.cover)
                .put("category", t.category)
                .put("state", t.state.name)
                .put("error", t.error ?: ""))
        }
        ctx.getSharedPreferences(TASK_PREFS, Context.MODE_PRIVATE)
            .edit().putString("tasks", arr.toString()).apply()
    }

    private fun meta(context: Context): SharedPreferences =
        context.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)

    private fun metaObj(context: Context, file: File): JSONObject? =
        meta(context).getString(file.name, null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun albumIdOf(context: Context, file: File): String =
        metaObj(context, file)?.optString("albumId")?.takeIf { it.isNotEmpty() }
            ?: file.name.substringBefore('_')

    fun titleOf(context: Context, file: File): String =
        metaObj(context, file)?.optString("title")?.takeIf { it.isNotEmpty() }
            ?: file.name.substringAfter('_', file.name).substringBeforeLast('.')

    fun categoryOf(context: Context, file: File): String =
        metaObj(context, file)?.optString("category") ?: ""

    /** "wnacg" for 紳士 downloads, "jm" otherwise (old records have no
     *  source field and are JM by definition). */
    fun sourceOf(context: Context, file: File): String =
        metaObj(context, file)?.optString("source")?.takeIf { it.isNotEmpty() }
            ?: if (albumIdOf(context, file).startsWith("wnacg-")) "wnacg" else "jm"

    fun coverOf(context: Context, file: File): String =
        metaObj(context, file)?.optString("cover") ?: ""

    data class ChapterMark(val title: String, val startPage: Int, val pageCount: Int,
                           val chapterId: String = "")

    fun chaptersOf(context: Context, file: File): List<ChapterMark> {
        val arr = metaObj(context, file)?.optJSONArray("chapters") ?: return emptyList()
        val out = mutableListOf<ChapterMark>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val t = o.optString("t").trim()
            val p = o.optInt("p", -1)
            val c = o.optInt("c", 0)
            if (t.isNotEmpty() && p >= 0) out.add(ChapterMark(t, p, c, o.optString("id")))
        }
        return if (out.size > 1) out else emptyList()
    }

    /** All chapter marks incl. single-chapter (progress sync); chaptersOf
     *  stays >1-only for the directory UI. */
    fun chaptersAllOf(context: Context, file: File): List<ChapterMark> {
        val arr = metaObj(context, file)?.optJSONArray("chapters") ?: return emptyList()
        val out = mutableListOf<ChapterMark>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val t = o.optString("t").trim(); val pg = o.optInt("p", -1)
            if (t.isNotEmpty() && pg >= 0)
                out.add(ChapterMark(t, pg, o.optInt("c", 0), o.optString("id")))
        }
        return out
    }

    /** Downloaded progress shares the online store: JM -> ReadHistory
     *  (albumId -> chapterId+page), wnacg -> WnacgStore history page.
     *  Only files inside the downloads dir sync; external PDFs keep a
     *  local fallback page in meta. Deleting a download never clears
     *  the shared online progress. */
    private fun isDownloadFile(context: Context, file: File): Boolean =
        runCatching { file.canonicalFile.parentFile == dir(context).canonicalFile }
            .getOrDefault(false)

    fun restorePdfPage(context: Context, file: File, pageCount: Int): Int {
        if (pageCount <= 0) return 0
        val fallback = metaObj(context, file)?.optInt("pdfPage", -1) ?: -1
        if (!isDownloadFile(context, file))
            return fallback.coerceIn(0, pageCount - 1).takeIf { fallback >= 0 } ?: 0
        val albumId = albumIdOf(context, file)
        if (sourceOf(context, file) == "wnacg" || albumId.startsWith("wnacg-")) {
            WnacgStore.init(context)
            val pg = WnacgStore.lastPage(albumId.removePrefix("wnacg-"))
            if (pg != null) return (pg - 1).coerceIn(0, pageCount - 1)
        } else {
            ReadHistory.init(context)
            val e = ReadHistory.entryFor(albumId)
            if (e != null) {
                val marks = chaptersAllOf(context, file)
                val mark = marks.firstOrNull { it.chapterId.isNotEmpty() && it.chapterId == e.chapterId }
                    ?: marks.firstOrNull { it.title == e.chapterId }
                if (mark != null) {
                    val within = (e.page - 1).coerceAtLeast(0)
                    val cap = if (mark.pageCount > 0) mark.pageCount - 1 else within
                    return (mark.startPage + minOf(within, cap)).coerceIn(0, pageCount - 1)
                }
                if (marks.isEmpty() && fallback >= 0)
                    return fallback.coerceIn(0, pageCount - 1)
            }
        }
        return if (fallback >= 0) fallback.coerceIn(0, pageCount - 1) else 0
    }

    fun savePdfProgress(context: Context, file: File, page: Int, pageCount: Int) {
        if (pageCount <= 0) return
        val pg = page.coerceIn(0, pageCount - 1)
        // Local fallback page (old downloads without chapter marks).
        metaObj(context, file)?.let { obj ->
            obj.put("pdfPage", pg)
            meta(context).edit().putString(file.name, obj.toString()).apply()
        }
        if (!isDownloadFile(context, file)) return
        val albumId = albumIdOf(context, file)
        val title = titleOf(context, file)
        if (sourceOf(context, file) == "wnacg" || albumId.startsWith("wnacg-")) {
            WnacgStore.init(context)
            val aid = albumId.removePrefix("wnacg-")
            val cur = WnacgStore.history().firstOrNull { it.aid == aid }
            WnacgStore.recordProgress(
                WnacgComic(aid, title, coverOf(context, file),
                    cur?.pages ?: pageCount, ""), pg + 1)
        } else {
            val marks = chaptersAllOf(context, file)
            val mark = marks.lastOrNull { it.startPage <= pg } ?: marks.firstOrNull()
            if (mark != null && mark.chapterId.isNotEmpty()) {
                ReadHistory.init(context)
                ReadHistory.record(albumId, title, mark.chapterId,
                    pg - mark.startPage + 1)
            }
        }
    }

    fun pagesOf(context: Context, file: File): Int =
        metaObj(context, file)?.optInt("pages") ?: 0

    fun saveMeta(context: Context, file: File, albumId: String, title: String,
                 source: String = "jm", cover: String = "", pages: Int = 0,
                 category: String = "", chapters: List<ChapterMark> = emptyList()) {
        val obj = metaObj(context, file) ?: JSONObject()
        obj.put("albumId", albumId)
        obj.put("title", title)
        obj.put("source", source)
        if (cover.isNotEmpty()) obj.put("cover", cover)
        if (pages > 0) obj.put("pages", pages)
        if (category.isNotEmpty() && obj.optString("category").isEmpty()) {
            obj.put("category", category)
        }
        if (chapters.isNotEmpty()) {
            val arr = org.json.JSONArray()
            chapters.forEach { ch ->
                arr.put(JSONObject()
                    .put("t", ch.title)
                    .put("p", ch.startPage)
                    .put("c", ch.pageCount)
                    .put("id", ch.chapterId))
            }
            obj.put("chapters", arr)
        } else {
            obj.remove("chapters")
        }
        meta(context).edit().putString(file.name, obj.toString()).apply()
    }

    fun setCategory(context: Context, file: File, category: String) {
        val obj = metaObj(context, file) ?: JSONObject()
        obj.put("category", category)
        meta(context).edit().putString(file.name, obj.toString()).apply()
    }

    fun forgetMeta(context: Context, fileName: String) {
        meta(context).edit().remove(fileName).apply()
    }

    fun dir(context: Context): File = File(context.filesDir, "Downloads").apply { mkdirs() }
    private fun stagingDir(context: Context, albumId: String): File =
        File(dir(context), ".staging-$albumId").apply { mkdirs() }
    private fun pageFile(stage: File, idx: Int) = File(stage, "%05d.jpg".format(idx))

    private fun cleanTempStageFiles(stage: File) {
        if (!stage.isDirectory) return
        stage.listFiles { f -> f.isFile && f.name.endsWith(".tmp") }?.forEach { it.delete() }
    }

    /** Verify a staged JPEG has valid SOI (FFD8) and EOI (FFD9) markers so a
     *  truncated file from an abrupt kill or older build is never skipped on
     *  resume and never breaks PDF assembly. */
    private fun isValidStagedJpeg(file: File): Boolean {
        if (!file.isFile) return false
        val len = file.length()
        if (len < 4L) return false
        return runCatching {
            java.io.RandomAccessFile(file, "r").use { raf ->
                if (raf.read() != 0xFF || raf.read() != 0xD8) return@use false
                raf.seek(len - 2L)
                raf.read() == 0xFF && raf.read() == 0xD9
            }
        }.getOrDefault(false)
    }

    /** Write a staged JPEG via a hidden temp file and rename into place so
     *  process death mid-compress can never leave a half-written %05d.jpg. */
    private fun writeStagedJpegAtomic(stage: File, out: File, bmp: Bitmap): Boolean {
        val tmp = File(stage, ".${out.name}.tmp")
        try {
            tmp.outputStream().buffered().use {
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, 88, it)) return false
                it.flush()
            }
            if (!isValidStagedJpeg(tmp)) return false
            if (out.exists()) out.delete()
            if (!tmp.renameTo(out)) {
                tmp.copyTo(out, overwrite = true)
                tmp.delete()
            }
            return isValidStagedJpeg(out)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    fun files(context: Context): List<File> {
        // Dotfiles are in-progress assembly temp files — never list them,
        // a half-written PDF must not be openable.
        val result = dir(context).listFiles { f ->
            f.isFile && !f.name.startsWith(".") && (f.extension == "pdf" || f.extension == "cbz")
        }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        val liveNames = result.mapTo(HashSet()) { it.name }
        val stale = meta(context).all.keys.filter { it !in liveNames }
        if (stale.isNotEmpty()) meta(context).edit().also { edit -> stale.forEach(edit::remove) }.apply()
        return result
    }

    fun taskFor(albumId: String): Task? = tasks.firstOrNull { it.albumId == albumId }

    fun isDownloaded(context: Context, albumId: String): Boolean =
        files(context).any { albumIdOf(context, it) == albumId }

    fun fileFor(context: Context, albumId: String): File? =
        files(context).firstOrNull { albumIdOf(context, it) == albumId }

    fun share(context: Context, file: File) {
        val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = if (file.extension == "pdf") "application/pdf" else "application/vnd.comicbook+zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享文件").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Best effort: also drop a copy into the system Downloads folder (Android 10+). */
    private fun exportToDownloads(context: Context, file: File) {
        if (Build.VERSION.SDK_INT < 29) return
        try {
            val resolver = context.contentResolver
            // Replace our previous export of the same book instead of
            // piling up duplicates in the system Downloads folder.
            runCatching {
                resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads._ID),
                    "${MediaStore.Downloads.DISPLAY_NAME} = ? AND " +
                        "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                    arrayOf(file.name, "Download/JMReader%"), null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        runCatching {
                            resolver.delete(
                                android.content.ContentUris.withAppendedId(
                                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, id),
                                null, null)
                        }
                    }
                }
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/JMReader")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
            var ok = false
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                }
                ok = true
            } catch (e: Exception) { /* fall through to cleanup */ }
            if (ok) {
                // Publish only once fully written, so the exported copy is
                // never visible half-finished.
                runCatching {
                    resolver.update(uri, ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }, null, null)
                }
            } else runCatching { resolver.delete(uri, null, null) }
        } catch (e: Exception) { /* export is best-effort; the in-app copy is authoritative */ }
    }

    /** Ask for notification permission at download time (Android 13+).
     *  Denied is fine: the foreground service still runs, its
     *  notification just stays hidden — never crash or block. */
    private fun requestNotifyPermission(context: Context) {
        if (Build.VERSION.SDK_INT < 33) return
        val activity = context as? android.app.Activity ?: return
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            activity, android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) runCatching {
            activity.requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1001)
        }
    }

    /** Returns "started" / "running" / "done" (already downloaded — the
     *  existing file is kept, no silent full re-download over it). */
    fun enqueue(context: Context, album: JmApi.Album): String {
        init(context)
        requestNotifyPermission(context)
        val existing = taskFor(album.id)
        if (existing?.state == State.RUNNING) return "running"
        if (isDownloaded(context, album.id)) {
            if (existing == null) {
                tasks.add(0, Task(album, null, "", State.DONE, 0, 0))
            } else existing.state = State.DONE
            return "done"
        }
        val task = existing ?: Task(album, null, "", State.RUNNING, 0, 0).also { tasks.add(0, it) }
        run(context, task) {
            val detail = JmApi.album(album.id)
            val chapters = parseSeries(detail, album.id)
            // Resolve chapter page lists 4-way (was unbounded parallel —
            // a long series fired hundreds of requests at once and sat
            // at 0/0 looking stuck). Each chapter retries 3 times; a
            // chapter that still fails doesn't kill the others, it is
            // reported by name after the rest resolve.
            withContext(Dispatchers.Main) {
                task.phase = Phase.RESOLVING; task.total = chapters.size; task.done = 0
            }
            val resolved = AtomicInteger(0)
            val failedChapters = java.util.Collections.synchronizedList(mutableListOf<String>())
            val sem = Semaphore(4)
            val chapterImages: List<List<String>> = coroutineScope {
                chapters.map { (cid, label) ->
                    async {
                        val imgs = sem.withPermit {
                            var result: List<String>? = null
                            var attempt = 0
                            while (result == null && attempt < 3) {
                                attempt++
                                try {
                                    val arr = JmApi.chapter(cid, preferSingleHost = true).optJSONArray("images")
                                    result = (0 until (arr?.length() ?: 0))
                                        .map { arr!!.optString(it) }
                                } catch (e: Exception) {
                                    if (attempt < 3) kotlinx.coroutines.delay(400L * attempt)
                                }
                            }
                            result
                        }
                        if (imgs == null) failedChapters.add(label)
                        val n = resolved.incrementAndGet()
                        withContext(Dispatchers.Main) { task.done = n }
                        DownloadService.update(appContext)
                        imgs ?: emptyList()
                    }
                }.awaitAll()
            }
            if (failedChapters.isNotEmpty()) {
                val shown = failedChapters.take(6).joinToString("、")
                val more = if (failedChapters.size > 6) "…" else ""
                throw IllegalStateException(
                    "解析失败：${failedChapters.size} 章拉不到（$shown$more），检查网络后重试")
            }
            val pages = mutableListOf<Pair<String, String>>()
            val chapterMarks = mutableListOf<ChapterMark>()
            chapters.zip(chapterImages).forEach { (ref, files) ->
                if (files.isNotEmpty()) {
                    chapterMarks.add(ChapterMark(ref.second, pages.size, files.size, ref.first))
                    files.forEach { pages.add(ref.first to it) }
                }
            }
            val jobs = pages.map { (cid, f) ->
                PageJob(
                    // Downloads get a wider per-page budget than the
                    // reader's 18s: slow hosts deserve a longer chance
                    // when nobody is staring at a spinner.
                    fetchRaw = { JmApi.fetchPhoto(cid, f, budgetMs = 45_000L) },
                    decode = { raw -> Descramble.decode(raw, cid, f) },
                )
            }
            ResolvedBook(jobs, chapterMarks)
        }
        return "started"
    }

    fun enqueueWnacg(context: Context, comic: WnacgComic, category: String = ""): String {
        init(context)
        requestNotifyPermission(context)
        val id = "wnacg-${comic.aid}"
        val existing = taskFor(id)
        if (existing?.state == State.RUNNING) return "running"
        if (isDownloaded(context, id)) {
            if (existing == null) {
                tasks.add(0, Task(null, comic, category, State.DONE, 0, 0))
            } else existing.state = State.DONE
            return "done"
        }
        val task = existing ?: Task(null, comic, category, State.RUNNING, 0, 0)
            .also { tasks.add(0, it) }
        run(context, task) {
            val jobs = WnacgClient.pageUrls(comic.aid, expectedPages = comic.pages).map { url ->
                PageJob(
                    fetchRaw = { WnacgClient.fetchPageBytes(url) },
                    decode = { raw -> WnacgClient.decodePageBitmap(raw) },
                )
            }
            ResolvedBook(jobs)
        }
        return "started"
    }

    /** Drop finished (done/failed) job rows, iOS clearFinished. Running
     *  and paused jobs stay — paused rows are the only resume entry for
     *  staged pages, so clearing must never drop them. Downloaded files
     *  and staged pages are untouched. */
    fun clearFinished() {
        tasks.removeAll { it.state == State.DONE || it.state == State.FAILED }
        saveTasks()
    }

    /** Discard a paused or failed task and remove its staged page cache. */
    fun discard(context: Context, task: Task) {
        if (task.state == State.RUNNING) return
        val appCtx = context.applicationContext
        appContext = appCtx
        tasks.remove(task)
        saveTasks()
        val stage = File(dir(appCtx), ".staging-${task.albumId}")
        scope.launch { stage.deleteRecursively() }
    }

    /** Source-aware retry / resume for the downloads page. Restored
     *  tasks carry no album/comic object, so rebuild a minimal one from
     *  the persisted identity — enqueue only needs id + title. */
    fun retry(context: Context, task: Task) {
        when {
            task.wnacg != null -> enqueueWnacg(context, task.wnacg, task.category)
            task.album != null -> enqueue(context, task.album)
            task.source == "wnacg" -> enqueueWnacg(context,
                WnacgComic(task.albumId.removePrefix("wnacg-"), task.title,
                    task.cover, 0, ""), task.category)
            else -> enqueue(context,
                JmApi.Album(task.albumId, task.title, "", emptyList(), "", ""))
        }
    }

    /** Separates raw network download from bitmap decode/descramble so we can
     *  keep 6 downloads in flight while capping simultaneous decoded bitmaps
     *  at 2 to prevent OOM on tall/high-res multi-volume series. */
    private class PageJob(
        val fetchRaw: suspend () -> ByteArray,
        val decode: (ByteArray) -> Bitmap,
    )

    private data class ResolvedBook(
        val jobs: List<PageJob>,
        val chapters: List<ChapterMark> = emptyList(),
    )

    /** Shared pipeline: resolve page jobs, stage each page atomically to a JPEG
     *  on disk (6-way in-flight download, 2-way decode/compress, 3 attempts per
     *  page; valid pages already on disk are skipped so a retry resumes), then
     *  stream the staged pages into a PDF. A page that still fails after retries
     *  fails the whole job with an explicit missing-page report — never a
     *  silently incomplete PDF marked done (iOS build 108 semantics). */
    private fun run(context: Context, task: Task,
                    resolve: suspend () -> ResolvedBook) {
        task.state = State.RUNNING
        task.phase = Phase.RESOLVING
        task.done = 0
        task.total = 0
        task.error = null
        val appCtx = context.applicationContext
        appContext = appCtx
        saveTasks()
        // Foreground service keeps the process alive in the background;
        // best-effort — if the system refuses, the download still runs
        // in-process and the persisted record covers a kill.
        DownloadService.start(appCtx)
        scope.launch {
            try {
                val book = resolve()
                val jobs = book.jobs
                if (jobs.isEmpty()) throw IllegalStateException("没有可下载的页面")
                val stage = stagingDir(appCtx, task.albumId)
                cleanTempStageFiles(stage)
                // Counter starts at the already-staged valid count and only
                // newly fetched pages increment it — counting skipped pages
                // again pushed done past total on every resume / repeat
                // download and broke the progress UI.
                val counter = AtomicInteger(
                    jobs.indices.count { isValidStagedJpeg(pageFile(stage, it)) })
                withContext(Dispatchers.Main) {
                    task.phase = Phase.DOWNLOADING
                    task.total = jobs.size; task.done = counter.get()
                    DownloadService.update(appCtx)
                }
                val missing = java.util.Collections.synchronizedList(mutableListOf<Int>())
                val inFlightSem = Semaphore(6)
                val decodeSem = Semaphore(2)
                coroutineScope {
                    jobs.mapIndexed { idx, job ->
                        async {
                            val out = pageFile(stage, idx)
                            val alreadyStaged = isValidStagedJpeg(out)
                            if (!alreadyStaged) {
                                if (out.exists()) out.delete()
                                inFlightSem.withPermit {
                                    var ok = false
                                    var attempt = 0
                                    while (!ok && attempt < 3) {
                                        attempt++
                                        try {
                                            val raw = job.fetchRaw()
                                            ok = decodeSem.withPermit {
                                                val bmp = job.decode(raw)
                                                try {
                                                    writeStagedJpegAtomic(stage, out, bmp)
                                                } finally {
                                                    if (!bmp.isRecycled) bmp.recycle()
                                                }
                                            }
                                        } catch (e: Throwable) {
                                            if (e is kotlinx.coroutines.CancellationException) throw e
                                            if (e is OutOfMemoryError) System.gc()
                                            if (attempt < 3) {
                                                kotlinx.coroutines.delay(
                                                    if (e is OutOfMemoryError) 600L * attempt
                                                    else 300L * attempt)
                                            }
                                        }
                                    }
                                    if (!ok) {
                                        out.delete()
                                        missing.add(idx)
                                    }
                                }
                            }
                            if (!alreadyStaged) {
                                val n = counter.incrementAndGet()
                                withContext(Dispatchers.Main) {
                                    task.done = n
                                    if (n % 10 == 0 || n == jobs.size) {
                                        DownloadService.update(appCtx)
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }
                if (missing.isNotEmpty()) {
                    val shown = missing.sorted().take(8).joinToString("、") { "第 ${it + 1} 页" }
                    val more = if (missing.size > 8) "…" else ""
                    throw IllegalStateException(
                        "下载失败：缺 ${missing.size} 页（$shown$more），检查网络后重试")
                }
                // Assemble the PDF one page at a time from disk, so a long
                // book never sits in memory as raw bitmaps. Write to a
                // hidden temp file first and rename into place only when
                // complete: the final name must never point at a
                // half-written PDF (tapping it mid-assembly, or
                // re-downloading over a good copy, used to surface as
                // 「无法打开这个文件」).
                withContext(Dispatchers.Main) {
                    task.phase = Phase.ASSEMBLING; task.done = 0; task.total = jobs.size
                    DownloadService.update(appCtx)
                }
                val safeTitle = task.title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(40)
                val outFile = File(dir(appCtx), "${task.albumId}_$safeTitle.pdf")
                val tmpFile = File(dir(appCtx), ".tmp-${task.albumId}.pdf")
                val pageFiles = jobs.indices.map { pageFile(stage, it) }
                try {
                    writeJpegPagesToPdf(pageFiles, tmpFile, book.chapters) { assembled ->
                        if (assembled % 10 == 0 || assembled == jobs.size) {
                            withContext(Dispatchers.Main) {
                                task.done = assembled
                                DownloadService.update(appCtx)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    tmpFile.delete()
                    throw t
                }
                if (tmpFile.length() == 0L) {
                    tmpFile.delete()
                    throw IllegalStateException("PDF 生成失败")
                }
                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
                exportToDownloads(appCtx, outFile)
                saveMeta(appCtx, outFile, task.albumId, task.title,
                    source = task.source, cover = task.cover, pages = jobs.size,
                    category = task.category.ifEmpty {
                        if (task.source == "wnacg") "紳士漫畫" else ""
                    },
                    chapters = book.chapters)
                stage.deleteRecursively()
                withContext(Dispatchers.Main) {
                    task.state = State.DONE
                    saveTasks()
                }
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // Staged pages stay on disk: tapping 继续 resumes from them.
                withContext(Dispatchers.Main) {
                    task.error = e.message ?: e.javaClass.simpleName
                    task.state = State.FAILED
                    saveTasks()
                }
            } finally {
                withContext(Dispatchers.Main + NonCancellable) {
                    if (tasks.none { it.state == State.RUNNING }) {
                        DownloadService.stop(appCtx)
                    } else DownloadService.update(appCtx)
                }
            }
        }
    }

    private fun pdfUtf16BeHex(s: String): String {
        val bytes = s.toByteArray(Charsets.UTF_16BE)
        val sb = StringBuilder(4 + bytes.size * 2)
        sb.append("FEFF")
        val hex = "0123456789ABCDEF"
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(hex[v ushr 4]).append(hex[v and 0x0F])
        }
        return sb.toString()
    }

    /** Stream staged JPEG files straight into a PDF 1.4 file via /DCTDecode
     *  without decoding bitmaps or buffering pages in native RAM. Keeps
     *  memory constant (< 2 MB even for 1000+ page series) and avoids
     *  Skia PdfDocument's 10-30x Flate re-compression bloat. Embeds PDF
     *  /Outlines chapter bookmarks when [chapters] has more than one entry. */
    private suspend fun writeJpegPagesToPdf(
        pageFiles: List<File>,
        outFile: File,
        chapters: List<ChapterMark> = emptyList(),
        onProgress: suspend (Int) -> Unit,
    ) {
        val pageCount = pageFiles.size
        val validChapters = if (chapters.size > 1) {
            chapters.filter { it.startPage in 0 until pageCount }
        } else emptyList()
        val hasOutlines = validChapters.size > 1
        val outlineRootObj = 3 + pageCount * 3
        val totalObjs = 2 + pageCount * 3 + if (hasOutlines) 1 + validChapters.size else 0
        val offsets = LongArray(totalObjs + 1)
        var pos = 0L

        java.io.BufferedOutputStream(java.io.FileOutputStream(outFile), 64 * 1024).use { out ->
            fun writeBytes(b: ByteArray, len: Int = b.size) {
                out.write(b, 0, len)
                pos += len
            }
            fun writeAscii(s: String) {
                val b = s.toByteArray(Charsets.US_ASCII)
                writeBytes(b)
            }

            // PDF 1.4 header + binary marker
            writeAscii("%PDF-1.4\n")
            writeBytes(byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A))

            // Obj 1: Catalog
            offsets[1] = pos
            if (hasOutlines) {
                writeAscii("1 0 obj\n<< /Type /Catalog /Pages 2 0 R /Outlines $outlineRootObj 0 R >>\nendobj\n")
            } else {
                writeAscii("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
            }

            // Obj 2: Pages tree (page objects are 3, 6, 9, ...)
            offsets[2] = pos
            val kids = buildString(pageCount * 8) {
                for (i in 0 until pageCount) {
                    if (i > 0) append(' ')
                    append(3 + i * 3).append(" 0 R")
                }
            }
            writeAscii("2 0 obj\n<< /Type /Pages /Kids [$kids] /Count $pageCount >>\nendobj\n")

            val copyBuf = ByteArray(16 * 1024)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }

            for (i in 0 until pageCount) {
                val imgFile = pageFiles[i]
                val imgLen = imgFile.length()
                if (!isValidStagedJpeg(imgFile)) {
                    imgFile.delete()
                    throw IllegalStateException("第 ${i + 1} 页图片缺失或损坏，请点击重试重新下载")
                }
                bounds.outWidth = 0
                bounds.outHeight = 0
                BitmapFactory.decodeFile(imgFile.absolutePath, bounds)
                val w = bounds.outWidth
                val h = bounds.outHeight
                if (w <= 0 || h <= 0) {
                    imgFile.delete()
                    throw IllegalStateException("第 ${i + 1} 页图片尺寸读取失败，请点击重试重新下载")
                }
                val colorSpace = jpegColorSpace(imgFile)

                val pageObj = 3 + i * 3
                val contentObj = 4 + i * 3
                val imgObj = 5 + i * 3

                // Page object
                offsets[pageObj] = pos
                writeAscii(
                    "$pageObj 0 obj\n" +
                        "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $w $h] " +
                        "/Resources << /XObject << /Im0 $imgObj 0 R >> >> " +
                        "/Contents $contentObj 0 R >>\nendobj\n"
                )

                // Content stream: draw image to fill MediaBox
                val content = "q\n$w 0 0 $h 0 0 cm\n/Im0 Do\nQ\n".toByteArray(Charsets.US_ASCII)
                offsets[contentObj] = pos
                writeAscii("$contentObj 0 obj\n<< /Length ${content.size} >>\nstream\n")
                writeBytes(content)
                writeAscii("\nendstream\nendobj\n")

                // Image XObject: raw JPEG passthrough (/DCTDecode)
                offsets[imgObj] = pos
                writeAscii(
                    "$imgObj 0 obj\n" +
                        "<< /Type /XObject /Subtype /Image /Width $w /Height $h " +
                        "/ColorSpace $colorSpace /BitsPerComponent 8 " +
                        "/Filter /DCTDecode /Length $imgLen >>\nstream\n"
                )
                imgFile.inputStream().use { input ->
                    var copied = 0L
                    while (true) {
                        val n = input.read(copyBuf)
                        if (n <= 0) break
                        writeBytes(copyBuf, n)
                        copied += n
                    }
                    if (copied != imgLen) {
                        imgFile.delete()
                        throw IllegalStateException("第 ${i + 1} 页写入长度不一致，请点击重试重新下载")
                    }
                }
                writeAscii("\nendstream\nendobj\n")

                onProgress(i + 1)
            }

            if (hasOutlines) {
                val firstItem = outlineRootObj + 1
                val lastItem = outlineRootObj + validChapters.size
                offsets[outlineRootObj] = pos
                writeAscii(
                    "$outlineRootObj 0 obj\n" +
                        "<< /Type /Outlines /First $firstItem 0 R /Last $lastItem 0 R /Count ${validChapters.size} >>\nendobj\n"
                )
                validChapters.forEachIndexed { idx, ch ->
                    val objId = outlineRootObj + 1 + idx
                    val pageObj = 3 + ch.startPage * 3
                    val titleHex = pdfUtf16BeHex(ch.title)
                    val prevPart = if (idx > 0) " /Prev ${objId - 1} 0 R" else ""
                    val nextPart = if (idx < validChapters.lastIndex) " /Next ${objId + 1} 0 R" else ""
                    offsets[objId] = pos
                    writeAscii(
                        "$objId 0 obj\n" +
                            "<< /Title <$titleHex> /Parent $outlineRootObj 0 R$prevPart$nextPart /Dest [$pageObj 0 R /Fit] >>\nendobj\n"
                    )
                }
            }

            // Cross-reference table (strict 20-byte entries)
            val xrefOffset = pos
            writeAscii("xref\n0 ${totalObjs + 1}\n")
            writeAscii("0000000000 65535 f \n")
            for (obj in 1..totalObjs) {
                writeAscii(String.format(java.util.Locale.US, "%010d 00000 n \n", offsets[obj]))
            }
            writeAscii(
                "trailer\n<< /Size ${totalObjs + 1} /Root 1 0 R >>\n" +
                    "startxref\n$xrefOffset\n%%EOF\n"
            )
            out.flush()
        }
    }

    /** Inspect JPEG SOF marker to distinguish 1-channel grayscale from RGB. */
    private fun jpegColorSpace(file: File): String {
        return runCatching {
            file.inputStream().buffered().use { s ->
                if (s.read() != 0xFF || s.read() != 0xD8) return@use "/DeviceRGB"
                while (true) {
                    var b = s.read()
                    if (b == -1) break
                    if (b != 0xFF) continue
                    do { b = s.read() } while (b == 0xFF)
                    if (b == -1 || b == 0xD9 || b == 0xDA) break
                    val lenHi = s.read()
                    val lenLo = s.read()
                    if (lenHi == -1 || lenLo == -1) break
                    val segLen = (lenHi shl 8) or lenLo
                    if (segLen < 2) break
                    if (b in 0xC0..0xC3 || b in 0xC5..0xC7 || b in 0xC9..0xCB || b in 0xCD..0xCF) {
                        // SOF payload: precision(1) + height(2) + width(2) + components(1)
                        var read = 0
                        var components = -1
                        while (read < 6) {
                            val v = s.read()
                            if (v == -1) break
                            if (read == 5) components = v
                            read++
                        }
                        return@use if (components == 1) "/DeviceGray" else "/DeviceRGB"
                    } else {
                        var toSkip = (segLen - 2).toLong()
                        while (toSkip > 0) {
                            val skipped = s.skip(toSkip)
                            if (skipped <= 0) {
                                if (s.read() == -1) break
                                toSkip--
                            } else {
                                toSkip -= skipped
                            }
                        }
                    }
                }
                "/DeviceRGB"
            }
        }.getOrDefault("/DeviceRGB")
    }
}

/** album.series -> ordered (chapterId, name) list; falls back to the album itself as a single chapter. */
fun parseSeries(detail: JSONObject, albumId: String): List<Pair<String, String>> {
    val arr = detail.optJSONArray("series")
    val out = mutableListOf<Triple<String, String, Int>>()
    if (arr != null) {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val sort = o.optInt("sort", i + 1)
            val raw = o.optString("name").trim()
            // Live payload shape: series names are "" for some chapters and a
            // bare episode number ("9", "10") for others — never a full label,
            // so build the display label here instead of showing the raw value.
            val label = when {
                raw.isEmpty() -> "第 $sort 话"
                raw.all { it.isDigit() } -> "第 $raw 话"
                else -> raw
            }
            out.add(Triple(o.optString("id"), label, sort))
        }
    }
    val sorted = out.sortedBy { it.third }.map { it.first to it.second }.filter { it.first.isNotEmpty() }
    return if (sorted.isEmpty()) listOf(albumId to detail.optString("name")) else sorted
}
