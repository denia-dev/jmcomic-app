package com.denia.jmreader

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Small in-memory cache of decoded reader pages. The next-chapter
 * preload warms it, and ReaderPage reads through it, so flipping to the
 * next chapter shows its first pages instantly. Capped; eldest evicted. */
object ReaderCache {
    private const val MAX_ENTRIES = 28
    private const val MAX_BYTES = 96L * 1024 * 1024
    private val map = LinkedHashMap<String, Bitmap>(32, 0.75f, true)
    private var totalBytes = 0L
    private val loadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<Bitmap>>()
    // Bound page fetching/decoding so visible pages are not starved by
    // preloads all racing the image pool at once.
    private val fetchSem = Semaphore(4)
    private val decodeSem = Semaphore(2)

    @Synchronized fun get(chapterId: String, file: String): Bitmap? = map["$chapterId/$file"]

    @Synchronized fun put(chapterId: String, file: String, bmp: Bitmap) {
        val key = "$chapterId/$file"
        map.remove(key)?.let { totalBytes -= it.allocationByteCount }
        map[key] = bmp
        totalBytes += bmp.allocationByteCount
        trimLocked()
    }

    @Synchronized private fun trimLocked() {
        val it = map.entries.iterator()
        while ((map.size > MAX_ENTRIES || totalBytes > MAX_BYTES) && it.hasNext()) {
            val e = it.next()
            totalBytes -= e.value.allocationByteCount
            it.remove()
        }
    }

    /** Drop half the cache to make room after an OOM. */
    @Synchronized fun trimForOom() {
        val target = totalBytes / 2
        val it = map.entries.iterator()
        while (totalBytes > target && it.hasNext()) {
            val e = it.next()
            totalBytes -= e.value.allocationByteCount
            it.remove()
        }
    }

    private suspend fun decodeProtected(bytes: ByteArray, chapterId: String, file: String): Bitmap =
        decodeSem.withPermit {
            withContext(Dispatchers.Default) {
                try {
                    Descramble.decode(bytes, chapterId, file)
                } catch (oom: OutOfMemoryError) {
                    trimForOom()
                    System.gc()
                    try {
                        Descramble.decode(bytes, chapterId, file)
                    } catch (_: OutOfMemoryError) {
                        throw IllegalStateException("图片内存不足")
                    }
                }
            }
        }

    /** 合并同页并发请求（可见页与预加载不会重复拉图），反混淆在后台线程执行。
     *  解码失败说明胜出节点给了坏图：熔断该节点并排除它换线重试一次。 */
    /** Preloads must never queue ahead of visible pages: they only
     *  fetch when a permit is immediately free, otherwise they skip. */
    private suspend fun <T> fetchPermit(preload: Boolean, block: suspend () -> T): T {
        if (!preload) return fetchSem.withPermit { block() }
        if (!fetchSem.tryAcquire()) throw IllegalStateException("预加载让位")
        try { return block() } finally { fetchSem.release() }
    }

    suspend fun getOrLoad(chapterId: String, file: String, preload: Boolean = false): Bitmap {
        get(chapterId, file)?.let { return it }
        val key = "$chapterId/$file"
        val deferred = inFlight.computeIfAbsent(key) {
            loadScope.async {
                try {
                    val (host, bytes) = fetchPermit(preload) {
                        JmApi.fetchPhotoWithHost(chapterId, file)
                    }
                    val decoded = try {
                        decodeProtected(bytes, chapterId, file)
                    } catch (e: IllegalStateException) {
                        if (e.message != "图片解码失败") throw e
                        Lines.markImgHostFailed(host)
                        val retryBytes = fetchPermit(preload) {
                            JmApi.fetchPhotoWithHost(chapterId, file, excludeHost = host).second
                        }
                        decodeProtected(retryBytes, chapterId, file)
                    }
                    put(chapterId, file, decoded)
                    decoded
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        return try {
            deferred.await()
        } catch (e: IllegalStateException) {
            // Joined a preload that yielded its permit: retry as visible.
            if (!preload && e.message == "预加载让位") getOrLoad(chapterId, file)
            else throw e
        }
    }
}

/** Chapter-info cache: stepping chapters (above all the preloaded next
 * one) swaps in place without a network round-trip. */
object ReaderDataCache {
    private val map = object : LinkedHashMap<String, JSONObject>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject>): Boolean = size > 6
    }
    @Synchronized fun get(id: String): JSONObject? = map[id]
    @Synchronized fun put(id: String, data: JSONObject) { map[id] = data }
}

private fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** In-reader brightness: drives this window only (system setting
 * untouched), restored to the previous window value on exit. The
 * chosen level persists in Settings and is re-applied next entry;
 * never set (-1) leaves the window following the system. */
@Composable
fun ReaderBrightnessEffect() {
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val window = context.findActivity()?.window
        val original = window?.attributes?.screenBrightness ?: -1f
        if (Settings.readerBrightness >= 0f && window != null) {
            window.attributes = window.attributes.apply {
                screenBrightness = Settings.readerBrightness
            }
        }
        onDispose {
            window?.let {
                it.attributes = it.attributes.apply { screenBrightness = original }
            }
        }
    }
}

@Composable
fun ReaderBrightnessRow() {
    val context = LocalContext.current
    var level by remember {
        mutableFloatStateOf(Settings.readerBrightness.takeIf { it >= 0f } ?: 0.7f)
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("亮度", color = Color.White, fontSize = 12.sp)
        Slider(
            value = level,
            onValueChange = { v ->
                level = v
                Settings.updateReaderBrightness(v)
                context.findActivity()?.window?.let { w ->
                    w.attributes = w.attributes.apply { screenBrightness = v }
                }
            },
            valueRange = 0.05f..1f,
            colors = SliderDefaults.colors(thumbColor = Pink, activeTrackColor = Pink),
            modifier = Modifier.weight(1f)
        )
    }
}

/** Sun button in the top chrome; the brightness slider only appears
 * in a small popup on tap, instead of a permanent full-width row. */
@Composable
fun ReaderBrightnessButton() {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) {
            Text("☀", color = Pink, fontSize = 16.sp)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, containerColor = Color(0xFF2B2B2B)) {
            Box(Modifier.width(260.dp)) { ReaderBrightnessRow() }
        }
    }
}

private fun LazyListState.isAtEnd(): Boolean {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull() ?: return false
    return last.index >= info.totalItemsCount - 1 &&
        last.offset + last.size <= info.viewportEndOffset + 1
}

@Composable
fun ReaderScreen(dest: ReaderDest, router: Router) {
    // Internal chapter state: stepping chapters swaps in place (like iOS)
    // instead of pop+push, so the pull transition can swap underneath its
    // cover. The reader is still a single destination — back pops it once.
    var cur by remember(dest) { mutableStateOf(dest) }
    val chapterId = cur.chapterId
    var chapter by remember(chapterId) { mutableStateOf<JSONObject?>(ReaderDataCache.get(chapterId)) }
    var error by remember(chapterId) { mutableStateOf<String?>(null) }
    var retryChapterTick by remember(chapterId) { mutableIntStateOf(0) }
    var loadElapsedSec by remember(chapterId, retryChapterTick) { mutableIntStateOf(0) }
    var loadStage by remember(chapterId, retryChapterTick) { mutableStateOf("准备中") }
    var nextPreview by remember(chapterId) { mutableStateOf<Bitmap?>(null) }
    var nextInfo by remember(chapterId) { mutableStateOf<Pair<String, String>?>(null) }
    val preloadScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    var preloadJob by remember(chapterId) { mutableStateOf<Job?>(null) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(Settings.readerMode) }
    var rtl by remember { mutableStateOf(Settings.readerRtl) }
    // Resume page (最近阅读 rail); chapter stepping builds a fresh dest
    // with startPage = 1, so this only bites on first open.
    var pageIdx by remember(chapterId) {
        mutableIntStateOf((cur.startPage - 1).coerceAtLeast(0))
    }

    // Immersive chrome: bars float over the content; hidden = system bars
    // hidden too. Back restores the bars before it pops (fork's pattern).
    var chromeVisible by remember { mutableStateOf(true) }
    var showChapters by remember { mutableStateOf(false) }
    val view = LocalView.current
    val context = LocalContext.current
    LaunchedEffect(chromeVisible) {
        val window = context.findActivity()?.window ?: return@LaunchedEffect
        val controller = WindowInsetsControllerCompat(window, view)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (chromeVisible) controller.show(WindowInsetsCompat.Type.systemBars())
        else controller.hide(WindowInsetsCompat.Type.systemBars())
    }
    DisposableEffect(Unit) {
        onDispose {
            context.findActivity()?.window?.let {
                WindowInsetsControllerCompat(it, view).show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
    BackHandler(enabled = showChapters) { showChapters = false }
    BackHandler(enabled = !showChapters && !chromeVisible) { chromeVisible = true }
    ReaderBrightnessEffect()

    // Pull-to-next-chapter transition state (scroll mode), mirroring iOS
    // build 75/76: the next chapter's first page rises with the pull,
    // covers the screen on a committed release, the chapter swaps
    // underneath, and the cover crossfades away.
    val pullState = remember { mutableFloatStateOf(0f) }
    val coverAlphaState = remember { mutableFloatStateOf(1f) }
    val coverState = remember { mutableStateOf(false) }
    val transState = remember { mutableStateOf(false) }
    var transitionTarget by remember { mutableStateOf<String?>(null) }
    var containerHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val pullCapPx = with(density) { 340.dp.toPx() }
    val pullThresholdPx = with(density) { 70.dp.toPx() }

    fun springBackPull() {
        scope.launch {
            Animatable(pullState.value).animateTo(0f, tween(200)) { pullState.value = value }
        }
    }

    fun commitNextChapter() {
        val next = nextInfo ?: return
        if (transState.value) return
        transState.value = true
        coverState.value = true
        transitionTarget = next.first
        view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        scope.launch {
            Animatable(pullState.value).animateTo(
                containerHeightPx.toFloat().coerceAtLeast(1f), tween(220)
            ) { pullState.value = value }
            cur = ReaderDest(next.first, cur.albumTitle, cur.albumId)
            Animatable(1f).animateTo(0f, tween(250)) { coverAlphaState.value = value }
            pullState.value = 0f
            coverAlphaState.value = 1f
            coverState.value = false
            transitionTarget = null
            transState.value = false
        }
    }

    // Release detection: when the scroll settles, a pull past the
    // threshold commits; a shorter pull springs back on its own.
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling && !transState.value && mode == "scroll") {
                if (pullState.value >= pullThresholdPx && nextInfo != null) commitNextChapter()
                else if (pullState.value > 0f) springBackPull()
            }
        }
    }

    val pullConnection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // Dragging back down while pulled: give the pull back
                // before the list itself scrolls.
                if (source == NestedScrollSource.Drag && pullState.value > 0f && available.y > 0f) {
                    val take = minOf(available.y, pullState.value)
                    pullState.value -= take
                    return Offset(0f, take)
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.Drag && !transState.value &&
                    available.y < 0f && listState.isAtEnd()
                ) {
                    pullState.value = minOf(pullState.value + (-available.y) * 0.55f, pullCapPx)
                    return available
                }
                return Offset.Zero
            }
        }
    }

    LaunchedEffect(chapterId, retryChapterTick) {
        loadElapsedSec = 0
        loadStage = JmApi.stageText
        while (chapter == null && error == null) {
            delay(1_000L)
            loadElapsedSec++
            loadStage = JmApi.stageText
        }
    }
    // UI watchdog: whatever the network layer does, the loading screen
    // must not spin past 20s. A late underlying result must not clear
    // this error; only the user's retry (tick change) restarts loading.
    LaunchedEffect(chapterId, retryChapterTick) {
        if (chapter != null) return@LaunchedEffect
        delay(20_000L)
        if (chapter == null && error == null) {
            error = "章节加载超时（20秒）· 阶段：${JmApi.stageText}"
        }
    }
    // Scroll positioning only after the chapter (and its LazyColumn)
    // exists: scrollToItem before first layout suspends forever and
    // would block the chapter request below from ever running.
    LaunchedEffect(chapterId, chapter != null) {
        val ch = chapter ?: return@LaunchedEffect
        if (mode != "scroll") return@LaunchedEffect
        val count = JmApi.chapterImages(ch).size
        if (count == 0) return@LaunchedEffect
        val resumeIdx = (cur.startPage - 1).coerceIn(0, count - 1)
        runCatching { listState.scrollToItem(resumeIdx) }
    }
    LaunchedEffect(chapterId, retryChapterTick) {
        error = null
        var ch = chapter ?: ReaderDataCache.get(chapterId)
        if (ch == null) {
            try {
                ch = JmApi.chapter(chapterId)
                ReaderDataCache.put(chapterId, ch)
                // Watchdog may have fired while this was in flight; its
                // error stands until the user retries.
                if (error != null) return@LaunchedEffect
                chapter = ch
            } catch (e: CancellationException) { throw e }
            catch (e: Throwable) {
                // Never leave error null here: the screen would spin
                // forever with no retry entry. Show the concrete cause
                // so a screenshot alone identifies the failure.
                if (error == null) {
                    val msg = e.message?.takeIf { it.isNotBlank() } ?: "章节加载失败，请重试"
                    error = "章节加载失败：$msg（${e.javaClass.simpleName}）"
                }
                return@LaunchedEffect
            }
        } else if (error == null) {
            chapter = ch
        }
        ReadingStats.recordChapter(
            albumId = cur.albumId.ifEmpty { chapterId },
            chapterId = chapterId)
        // Next-chapter preload (bounded, sequential — the iOS build-40
        // lesson): chapter data + the first 6 pages only, warmed into the
        // caches one at a time instead of a parallel storm. The first
        // page also becomes the pull-transition preview.
        val series = parseSeries(ch, chapterId)
        val idx = series.indexOfFirst { it.first == chapterId }
        val next = if (idx >= 0 && idx < series.size - 1) series[idx + 1] else null
        nextInfo = next
        if (next != null) {
            preloadJob?.cancel()
            preloadJob = preloadScope.launch {
                try {
                    // Let the visible pages of this chapter go first.
                    delay(1_200L)
                    val nch = JmApi.chapter(next.first, preferSingleHost = true)
                    ReaderDataCache.put(next.first, nch)
                    val nfiles = JmApi.chapterImages(nch)
                    for ((n, f) in nfiles.take(6).withIndex()) {
                        if (ReaderCache.get(next.first, f) == null) {
                            ReaderCache.getOrLoad(next.first, f, preload = true)
                        }
                        if (n == 0) nextPreview = ReaderCache.get(next.first, f)
                    }
                } catch (e: Exception) { /* preload is best-effort */ }
            }
        }
    }
    LaunchedEffect(chapterId) {
        while (true) { delay(10_000); ReadingStats.addSeconds(10) }
    }
    DisposableEffect(chapterId) { onDispose { preloadJob?.cancel() } }

    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .onSizeChanged { containerHeightPx = it.height }
    ) {
        val ch = chapter
        if (ch == null) {
            Column(Modifier.fillMaxSize()) {
                TopBar(title = cur.albumTitle) { router.pop() }
                if (error != null) ErrorText(error!!) { error = null; retryChapterTick++ }
                else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Pink)
                        Spacer(Modifier.height(16.dp))
                        Text(
                            "正在获取章节… 已等待 $loadElapsedSec 秒 · 阶段：$loadStage",
                            color = Color.Gray, fontSize = 13.sp
                        )
                    }
                }
            }
        } else {
            val files = JmApi.chapterImages(ch)
            val series = parseSeries(ch, chapterId)
            val curIdx = series.indexOfFirst { it.first == chapterId }
            val scrollPage by remember { derivedStateOf { (listState.firstVisibleItemIndex + 1).coerceIn(1, maxOf(1, files.size)) } }
            val pageNow = if (mode == "page") (pageIdx + 1).coerceIn(1, maxOf(1, files.size)) else scrollPage
            // Reading stats: count pages as they are actually reached
            // (both modes funnel through pageNow), never the whole
            // chapter at open.
            LaunchedEffect(pageNow, chapterId) {
                // files empty = chapter still loading; recording page 1
                // here would clobber the resume position before the jump.
                if (files.isEmpty()) return@LaunchedEffect
                ReadingStats.recordPage(chapterId, pageNow - 1, files.size)
                ReadHistory.record(cur.albumId, cur.albumTitle, chapterId, pageNow)
            }
            // 当前章向前预加载 4 页（顺序拉取，不发并发风暴）
            LaunchedEffect(pageNow, chapterId, files.size) {
                if (files.isEmpty()) return@LaunchedEffect
                val start = pageNow.coerceAtMost(files.size)
                val end = (start + 4).coerceAtMost(files.size)
                delay(250L)
                withContext(Dispatchers.IO) {
                    for (i in start until end) {
                        val f = files[i]
                        if (ReaderCache.get(chapterId, f) != null) continue
                        try {
                            ReaderCache.getOrLoad(chapterId, f, preload = true)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {}
                    }
                }
            }

            fun stepChapter(delta: Int) {
                val next = curIdx + delta
                if (next !in series.indices) return
                cur = ReaderDest(series[next].first, cur.albumTitle, cur.albumId)
            }

            // Content (full-bleed; the chrome floats over it).
            if (mode == "page" && files.isNotEmpty()) {
                // Horizontal swipe paging (issue #10); side tap zones
                // still step a page, center tap toggles chrome. RTL
                // flips the pager direction like iOS displayIndex.
                // key(): chapter stepping must rebuild the pager at
                // page 0, not keep the previous chapter's page.
                key(chapterId) {
                val pagerState = rememberPagerState(
                    initialPage = pageIdx.coerceIn(0, files.size - 1),
                    pageCount = { files.size }
                )
                LaunchedEffect(pagerState.currentPage) {
                    if (pagerState.currentPage != pageIdx) pageIdx = pagerState.currentPage
                }
                fun stepPage(delta: Int) {
                    val target = (pagerState.currentPage + delta)
                        .coerceIn(0, maxOf(0, files.size - 1))
                    scope.launch { pagerState.animateScrollToPage(target) }
                }
                Box(Modifier.fillMaxSize()) {
                    HorizontalPager(
                        state = pagerState,
                        reverseLayout = rtl,
                        modifier = Modifier.fillMaxSize()
                    ) { p ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            ReaderPage(chapterId, files[p])
                        }
                    }
                    Row(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(0.3f).fillMaxHeight().pointerInput(chapterId, rtl) {
                            detectTapGestures { stepPage(if (rtl) 1 else -1) }
                        })
                        Box(Modifier.weight(0.4f).fillMaxHeight().pointerInput(chapterId) {
                            detectTapGestures { chromeVisible = !chromeVisible }
                        })
                        Box(Modifier.weight(0.3f).fillMaxHeight().pointerInput(chapterId, rtl) {
                            detectTapGestures { stepPage(if (rtl) -1 else 1) }
                        })
                    }
                }
                }
            } else {
                Box(
                    Modifier.fillMaxSize().pointerInput(chapterId) {
                        detectTapGestures { offset ->
                            // Only the center area toggles chrome; taps
                            // elsewhere were too easy to trigger. Also a
                            // tap landing while the list is still
                            // scrolling/flinging doesn't toggle.
                            val inCenter = offset.x in size.width * 0.3f..size.width * 0.7f &&
                                offset.y in size.height / 3f..size.height * 2f / 3f
                            if (inCenter && !listState.isScrollInProgress && !transState.value) {
                                chromeVisible = !chromeVisible
                            }
                        }
                    }
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().nestedScroll(pullConnection)
                    ) {
                        itemsIndexed(files, key = { i, f -> "$i-$f" }) { _, file ->
                            ReaderPage(chapterId, file)
                        }
                        item {
                            Column(
                                Modifier.fillMaxWidth().padding(top = 28.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text("— 本话完 —", color = Color.Gray, fontSize = 12.sp)
                                Spacer(Modifier.height(96.dp))
                            }
                        }
                    }
                }
            }

            // Top chrome (overlay).
            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn() + slideInVertically { -it },
                exit = fadeOut() + slideOutVertically { -it },
                modifier = Modifier.align(Alignment.TopCenter)
            ) {
                Column(
                    Modifier.fillMaxWidth().background(
                        Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.75f), Color.Transparent))
                    ).windowInsetsPadding(WindowInsets.statusBars)
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = { router.pop() }) { Text("‹ 返回", color = Pink, fontSize = 15.sp) }
                        Column(Modifier.weight(1f)) {
                            Text(
                                ch.optString("name").ifEmpty { cur.albumTitle }, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold, color = Color.White,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                cur.albumTitle, fontSize = 11.sp, color = Color.White.copy(alpha = 0.65f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text("$pageNow / ${files.size}", fontSize = 12.sp, color = Color.White.copy(alpha = 0.8f))
                        ReaderBrightnessButton()
                    }
                }
            }

            // Mode switch: small translucent capsule tucked in the
            // bottom corner so it stays off the page artwork.
            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.BottomEnd)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(end = 10.dp, bottom = 72.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (mode == "page") {
                        Text(
                            if (rtl) "从右往左" else "从左往右",
                            color = Pink, fontSize = 10.sp,
                            modifier = Modifier
                                .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(50))
                                .border(0.5.dp, Pink.copy(alpha = 0.55f), RoundedCornerShape(50))
                                .clickable { rtl = !rtl; Settings.updateReaderRtl(rtl) }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    Text(
                        if (mode == "page") "翻页 · 切滚动" else "滚动 · 切翻页",
                        color = Pink, fontSize = 10.sp,
                        modifier = Modifier
                            .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(50))
                            .border(0.5.dp, Pink.copy(alpha = 0.55f), RoundedCornerShape(50))
                            .clickable {
                                mode = if (mode == "page") "scroll" else "page"
                                Settings.updateReaderMode(mode)
                                if (mode == "page") pageIdx = (scrollPage - 1).coerceIn(0, maxOf(0, files.size - 1))
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            // Bottom chrome (overlay): chapter stepping + directory entry.
            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn() + slideInVertically { it },
                exit = fadeOut() + slideOutVertically { it },
                modifier = Modifier.align(Alignment.BottomCenter)
            ) {
                Box(
                    Modifier.fillMaxWidth().background(
                        Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f)))
                    ).windowInsetsPadding(WindowInsets.navigationBars)
                ) {
                    ChapterNavRow(
                        curIdx = curIdx,
                        series = series,
                        onStep = { delta -> stepChapter(delta) },
                        onOpenChapters = { showChapters = true }
                    )
                }
            }

            if (showChapters && series.size > 1) {
                ReaderChapterSheet(
                    title = "目录 · 共 ${series.size} 话",
                    items = series.map { it.second to "" },
                    currentIndex = curIdx,
                    onSelect = { idx ->
                        showChapters = false
                        val targetId = series[idx].first
                        if (targetId != chapterId) {
                            cur = ReaderDest(targetId, cur.albumTitle, cur.albumId)
                        }
                    },
                    onDismiss = { showChapters = false }
                )
            }
        }

        // Pull-transition overlay (topmost): follows the pull, covers on
        // commit, crossfades away over the new chapter's first page.
        if (mode == "scroll" && (pullState.value > 0f || coverState.value)) {
            val stripPx = pullState.value
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .height(with(density) { stripPx.toDp() })
                    .clipToBounds()
                    .alpha(coverAlphaState.value)
                    .background(Color.Black)
                    .pointerInput(Unit) {
                        // Swallow stray touches while the transition is up.
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent().changes.forEach { it.consume() }
                            }
                        }
                    }
            ) {
                nextPreview?.let { bmp ->
                    Image(
                        bmp.asImageBitmap(), contentDescription = null,
                        contentScale = ContentScale.FillWidth,
                        modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter)
                    )
                }
                val next = nextInfo
                if (next != null && (stripPx > with(density) { 60.dp.toPx() } || coverState.value)) {
                    Text(
                        "下一话 · ${next.second}",
                        color = Color.White, fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.TopCenter)
                            .padding(top = if (coverState.value) 54.dp else 10.dp)
                            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
                if (coverState.value && transitionTarget != null && chapterId != transitionTarget) {
                    CircularProgressIndicator(
                        color = Pink,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
            }
        }
    }
}

@Composable
private fun ChapterNavRow(
    curIdx: Int,
    series: List<Pair<String, String>>,
    onStep: (Int) -> Unit,
    onOpenChapters: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (curIdx > 0) {
            OutlinedButton(onClick = { onStep(-1) }) { Text("上一章", color = Pink) }
        } else Spacer(Modifier.width(72.dp))
        if (series.size > 1) {
            val pos = if (curIdx >= 0) "${curIdx + 1}/${series.size}" else "${series.size}话"
            OutlinedButton(onClick = onOpenChapters) {
                Text("目录 $pos", color = Color.White, fontSize = 13.sp)
            }
        }
        if (curIdx >= 0 && curIdx < series.size - 1) {
            Button(
                onClick = { onStep(1) },
                colors = ButtonDefaults.buttonColors(containerColor = Pink)
            ) {
                Text("下一章", color = Color.White)
            }
        } else Spacer(Modifier.width(72.dp))
    }
}

/** Shared dark bottom chapter directory sheet used by both the online reader
 *  and the downloaded PDF viewer. */
@Composable
fun ReaderChapterSheet(
    title: String,
    items: List<Pair<String, String>>,
    currentIndex: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetListState = rememberLazyListState(
        initialFirstVisibleItemIndex = (currentIndex - 2).coerceAtLeast(0)
    )
    Box(
        Modifier.fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f))
            .clickable { onDismiss() }
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            color = Color(0xFF1A1A20),
            modifier = Modifier.align(Alignment.BottomCenter)
                .fillMaxWidth()
                .clickable(enabled = false) {}
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(bottom = 12.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, top = 12.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        title, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                        color = Color.White, modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onDismiss) { Text("关闭", color = Pink, fontSize = 13.sp) }
                }
                HorizontalDivider(thickness = 0.5.dp, color = Color.White.copy(alpha = 0.12f))
                LazyColumn(
                    state = sheetListState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)
                ) {
                    itemsIndexed(items) { idx, (label, subtitle) ->
                        val isCurrent = idx == currentIndex
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { onSelect(idx) }
                                .padding(horizontal = 18.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                label,
                                fontSize = 14.sp,
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                color = if (isCurrent) Pink else Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (subtitle.isNotEmpty()) {
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    subtitle,
                                    fontSize = 12.sp,
                                    color = if (isCurrent) Pink.copy(alpha = 0.85f)
                                    else Color.White.copy(alpha = 0.55f)
                                )
                            } else if (isCurrent) {
                                Spacer(Modifier.width(10.dp))
                                Text("当前", fontSize = 12.sp, color = Pink)
                            }
                        }
                        if (idx < items.lastIndex) {
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 18.dp),
                                thickness = 0.5.dp,
                                color = Color.White.copy(alpha = 0.08f)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReaderPage(chapterId: String, file: String) {
    var bmp by remember(chapterId, file) { mutableStateOf<Bitmap?>(ReaderCache.get(chapterId, file)) }
    var failed by remember(chapterId, file) { mutableStateOf<String?>(null) }
    var retryTick by remember(chapterId, file) { mutableIntStateOf(0) }
    LaunchedEffect(chapterId, file, retryTick) {
        if (bmp != null) return@LaunchedEffect
        failed = null
        try {
            bmp = ReaderCache.getOrLoad(chapterId, file)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            failed = t.message?.takeIf { it.isNotBlank() } ?: "未知错误"
        }
    }
    val b = bmp
    if (b != null) {
        Image(
            b.asImageBitmap(), contentDescription = null,
            contentScale = ContentScale.FillWidth, modifier = Modifier.fillMaxWidth()
        )
    } else {
        Box(
            Modifier.fillMaxWidth().aspectRatio(0.72f)
                .then(if (failed != null) Modifier.clickable { retryTick++ } else Modifier),
            contentAlignment = Alignment.Center
        ) {
            if (failed != null) Text("这一页加载失败（$failed），点此重试", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            else CircularProgressIndicator(color = Pink)
        }
    }
}
