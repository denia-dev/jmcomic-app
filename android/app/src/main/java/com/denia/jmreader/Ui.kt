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
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import coil.compose.AsyncImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
    MaterialTheme(colorScheme = scheme, content = content)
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
data class CategoryDest(val slug: String, val name: String) : Dest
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
object WnacgFavouritesDest : Dest
object WnacgHistoryDest : Dest

class Router {
    val stack = mutableStateListOf<Dest>()
    fun push(d: Dest) { stack.add(d) }
    fun pop() { if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) }
}

// ---------- shared bits ----------
@Composable
fun CoverImage(id: String, modifier: Modifier = Modifier) {
    // Walk the image-host pool on failure instead of dying with the front
    // host; the host that answers gets promoted for every later image.
    val hosts = Lines.orderedImgHosts()
    var idx by remember(id) { mutableStateOf(0) }
    val host = hosts.getOrNull(idx) ?: JmApi.imgHost
    AsyncImage(
        model = "https://$host/media/albums/${id}_3x4.jpg",
        contentDescription = null,
        contentScale = ContentScale.Crop,
        onSuccess = { Lines.promoteImgHost(host) },
        onError = { if (idx < hosts.size - 1) idx++ },
        modifier = modifier
            .aspectRatio(3f / 4f)
            .clip(RoundedCornerShape(10.dp))
    )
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
    enum class State { RUNNING, DONE, FAILED }
    /** One download job. [album] is set for JM jobs, [wnacg] for 紳士 jobs;
     *  [albumId] is the record id — 紳士 ids carry a "wnacg-" prefix so the
     *  two sources can never collide (iOS build 108 semantics). */
    class Task(
        val album: JmApi.Album?,
        val wnacg: WnacgComic?,
        val category: String,
        state0: State, done0: Int, total0: Int,
    ) {
        val albumId: String = wnacg?.let { "wnacg-${it.aid}" } ?: album!!.id
        val title: String = wnacg?.title ?: album!!.name
        val source: String = if (wnacg != null) "wnacg" else "jm"
        val cover: String = wnacg?.cover ?: ""
        var state by androidx.compose.runtime.mutableStateOf(state0)
        var done by androidx.compose.runtime.mutableIntStateOf(done0)
        var total by androidx.compose.runtime.mutableIntStateOf(total0)
        var error by androidx.compose.runtime.mutableStateOf<String?>(null)
    }
    val tasks = mutableStateListOf<Task>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val META_PREFS = "jm.downloadMeta"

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

    fun pagesOf(context: Context, file: File): Int =
        metaObj(context, file)?.optInt("pages") ?: 0

    fun saveMeta(context: Context, file: File, albumId: String, title: String,
                 source: String = "jm", cover: String = "", pages: Int = 0,
                 category: String = "") {
        val obj = metaObj(context, file) ?: JSONObject()
        obj.put("albumId", albumId)
        obj.put("title", title)
        obj.put("source", source)
        if (cover.isNotEmpty()) obj.put("cover", cover)
        if (pages > 0) obj.put("pages", pages)
        if (category.isNotEmpty() && obj.optString("category").isEmpty()) {
            obj.put("category", category)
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

    /** Returns "started" / "running" / "done" (already downloaded — the
     *  existing file is kept, no silent full re-download over it). */
    fun enqueue(context: Context, album: JmApi.Album): String {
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
            val chapterImages: List<List<String>> = coroutineScope {
                chapters.map { (cid, _) ->
                    async {
                        val ch = JmApi.chapter(cid)
                        val imgs = ch.optJSONArray("images")
                        (0 until (imgs?.length() ?: 0)).map { imgs!!.optString(it) }
                    }
                }.awaitAll()
            }
            val pages = mutableListOf<Pair<String, String>>()
            chapters.zip(chapterImages).forEach { (ref, files) ->
                files.forEach { pages.add(ref.first to it) }
            }
            pages.map { (cid, f) -> suspend { Descramble.decode(JmApi.fetchPhoto(cid, f), cid, f) } }
        }
        return "started"
    }

    fun enqueueWnacg(context: Context, comic: WnacgComic, category: String = ""): String {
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
            WnacgClient.pageUrls(comic.aid).map { url ->
                suspend { WnacgClient.fetchPageBitmap(url) }
            }
        }
        return "started"
    }

    /** Drop finished (done/failed) job rows, iOS clearFinished. Running
     *  jobs stay; downloaded files and staged pages are untouched, so a
     *  cleared failure can still resume by re-enqueueing. */
    fun clearFinished() {
        tasks.removeAll { it.state != State.RUNNING }
    }

    /** Source-aware retry for the downloads page. */
    fun retry(context: Context, task: Task) {
        when {
            task.wnacg != null -> enqueueWnacg(context, task.wnacg, task.category)
            task.album != null -> enqueue(context, task.album)
        }
    }

    /** Shared pipeline: resolve page fetchers, stage each page to a JPEG on
     *  disk (8-way parallel, 3 attempts per page; pages already on disk are
     *  skipped so a retry resumes), then stream the staged pages into a PDF.
     *  A page that still fails after retries fails the whole job with an
     *  explicit missing-page report — never a silently incomplete PDF
     *  marked done (iOS build 108 semantics). */
    private fun run(context: Context, task: Task,
                    resolve: suspend () -> List<suspend () -> Bitmap>) {
        task.state = State.RUNNING
        task.error = null
        val appCtx = context.applicationContext
        scope.launch {
            try {
                val fetchers = resolve()
                if (fetchers.isEmpty()) throw IllegalStateException("没有可下载的页面")
                val stage = stagingDir(appCtx, task.albumId)
                // Counter starts at the already-staged count and only
                // newly fetched pages increment it — counting skipped
                // pages again pushed done past total on every resume /
                // repeat download and broke the progress UI.
                val counter = AtomicInteger(
                    fetchers.indices.count { pageFile(stage, it).let { f -> f.exists() && f.length() > 0 } })
                withContext(Dispatchers.Main) { task.total = fetchers.size; task.done = counter.get() }
                val missing = java.util.Collections.synchronizedList(mutableListOf<Int>())
                val sem = Semaphore(8)
                coroutineScope {
                    fetchers.mapIndexed { idx, fetch ->
                        async {
                            val out = pageFile(stage, idx)
                            val alreadyStaged = out.exists() && out.length() > 0
                            if (!alreadyStaged) {
                                sem.withPermit {
                                    var ok = false
                                    var attempt = 0
                                    while (!ok && attempt < 3) {
                                        attempt++
                                        try {
                                            val bmp = fetch()
                                            out.outputStream().buffered().use {
                                                bmp.compress(Bitmap.CompressFormat.JPEG, 88, it)
                                            }
                                            if (!bmp.isRecycled) bmp.recycle()
                                            ok = out.exists() && out.length() > 0
                                        } catch (e: Exception) {
                                            if (attempt < 3) kotlinx.coroutines.delay(300L * attempt)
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
                                withContext(Dispatchers.Main) { task.done = n }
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
                val safeTitle = task.title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(40)
                val outFile = File(dir(appCtx), "${task.albumId}_$safeTitle.pdf")
                val tmpFile = File(dir(appCtx), ".tmp-${task.albumId}.pdf")
                val doc = android.graphics.pdf.PdfDocument()
                try {
                    for (idx in fetchers.indices) {
                        val bmp = BitmapFactory.decodeFile(pageFile(stage, idx).absolutePath)
                            ?: throw IllegalStateException("bad page $idx")
                        val info = android.graphics.pdf.PdfDocument.PageInfo
                            .Builder(bmp.width, bmp.height, idx + 1).create()
                        val page = doc.startPage(info)
                        page.canvas.drawBitmap(bmp, 0f, 0f, null)
                        doc.finishPage(page)
                        bmp.recycle()
                    }
                    tmpFile.outputStream().buffered().use { doc.writeTo(it) }
                } finally {
                    doc.close()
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
                    source = task.source, cover = task.cover, pages = fetchers.size,
                    category = task.category.ifEmpty {
                        if (task.source == "wnacg") "紳士漫畫" else ""
                    })
                stage.deleteRecursively()
                withContext(Dispatchers.Main) { task.state = State.DONE }
            } catch (e: Exception) {
                // Staged pages stay on disk: tapping 继续 resumes from them.
                withContext(Dispatchers.Main) {
                    task.error = e.message ?: e.javaClass.simpleName
                    task.state = State.FAILED
                }
            }
        }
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
