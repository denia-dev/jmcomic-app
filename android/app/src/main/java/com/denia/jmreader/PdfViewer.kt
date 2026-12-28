package com.denia.jmreader

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

private fun Context.pdfFindActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.pdfFindActivity()
    else -> null
}

/** Display title for a downloaded PDF: downloads are stored as
 *  "<albumId>_<title>.pdf" (紳士 ids carry the wnacg- prefix), so strip
 *  that id prefix; imported/external files keep their own name. */
private fun pdfDisplayTitle(file: File): String {
    val base = file.nameWithoutExtension
    val prefix = base.substringBefore('_', "")
    val idLike = prefix.isNotEmpty() &&
        (prefix.all { it.isDigit() } || prefix.startsWith("wnacg-"))
    return if (idLike) base.substringAfter('_') else base
}

/** Built-in viewer for downloaded PDFs (system PdfRenderer), vertical
 *  continuous scroll. Chrome mirrors the online reader and iOS
 *  LocalPdfView (build 109): full-bleed black surface, tap toggles the
 *  floating top bar (back / title / page count) and the bottom page
 *  slider; hidden chrome also hides the system bars, and back first
 *  restores the chrome before it pops. */
@Composable
fun PdfViewerScreen(file: File, onBack: () -> Unit) {
    val context = LocalContext.current
    val fd = remember(file) {
        runCatching { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }.getOrNull()
    }
    val renderer = remember(fd) { fd?.let { runCatching { PdfRenderer(it) }.getOrNull() } }
    val mutex = remember(renderer) { Mutex() }
    val pageCount = renderer?.pageCount ?: 0
    val chapters = remember(file, pageCount) {
        DownloadManager.chaptersOf(context, file)
            .filter { it.startPage in 0 until pageCount }
            .let { if (it.size > 1) it else emptyList() }
    }
    val initialPage = remember(file, pageCount) {
        if (pageCount > 0) DownloadManager.restorePdfPage(context, file, pageCount) else 0
    }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialPage)
    val scope = rememberCoroutineScope()
    var chromeVisible by remember(file) { mutableStateOf(true) }
    var showChapters by remember(file) { mutableStateOf(false) }
    var mode by remember(file) { mutableStateOf(Settings.downloadedReaderMode) }
    var rtl by remember(file) { mutableStateOf(Settings.downloadedReaderRtl) }
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { maxOf(1, pageCount) })
    val currentPage by remember(pageCount, mode) {
        derivedStateOf {
            if (mode == "page") pagerState.currentPage.coerceIn(0, maxOf(0, pageCount - 1))
            else listState.firstVisibleItemIndex.coerceIn(0, maxOf(0, pageCount - 1))
        }
    }
    val curChapterIdx by remember(chapters, currentPage) {
        derivedStateOf {
            if (chapters.isEmpty()) -1
            else chapters.indexOfLast { it.startPage <= currentPage }.coerceAtLeast(0)
        }
    }

    fun seekTo(target: Int) {
        if (pageCount <= 0) return
        val page = target.coerceIn(0, pageCount - 1)
        scope.launch {
            runCatching {
                if (mode == "page") pagerState.scrollToPage(page)
                else listState.scrollToItem(page)
            }
        }
    }

    // 已下载进度与在线共用一份：翻动后节流 500ms 保存，退出补存；
    // 没翻动过不保存，避免打开即退出覆盖更新的在线话次。
    var hasNavigated by remember(file, pageCount) { mutableStateOf(false) }
    val latestPage by rememberUpdatedState(currentPage)
    val latestNavigated by rememberUpdatedState(hasNavigated)
    LaunchedEffect(file, pageCount, currentPage) {
        if (renderer == null || pageCount <= 0) return@LaunchedEffect
        if (currentPage != initialPage) hasNavigated = true
        if (!hasNavigated) return@LaunchedEffect
        delay(500L)
        DownloadManager.savePdfProgress(context, file, currentPage, pageCount)
    }

    val view = LocalView.current
    LaunchedEffect(chromeVisible) {
        val window = context.pdfFindActivity()?.window ?: return@LaunchedEffect
        val controller = WindowInsetsControllerCompat(window, view)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (chromeVisible) controller.show(WindowInsetsCompat.Type.systemBars())
        else controller.hide(WindowInsetsCompat.Type.systemBars())
    }
    DisposableEffect(file, pageCount, renderer, fd) {
        onDispose {
            if (renderer != null && pageCount > 0 && latestNavigated) {
                DownloadManager.savePdfProgress(context, file, latestPage, pageCount)
            }
            runCatching { renderer?.close() }
            runCatching { fd?.close() }
            context.pdfFindActivity()?.window?.let {
                WindowInsetsControllerCompat(it, view)
                    .show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
    BackHandler(enabled = showChapters) { showChapters = false }
    BackHandler(enabled = !showChapters && !chromeVisible) { chromeVisible = true }
    ReaderBrightnessEffect()

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (renderer == null) {
            Column(Modifier.fillMaxSize()) {
                TopBar(title = pdfDisplayTitle(file)) { onBack() }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("无法打开这个文件", color = Color.White)
                }
            }
            return@Box
        }
        val density = LocalDensity.current
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val targetW = with(density) { maxWidth.toPx() }.toInt().coerceAtLeast(1)
            if (mode == "page" && pageCount > 0) {
                // Horizontal swipe paging for downloaded books
                // (issue #10); side taps step, center tap toggles.
                Box(Modifier.fillMaxSize()) {
                    HorizontalPager(
                        state = pagerState,
                        reverseLayout = rtl,
                        modifier = Modifier.fillMaxSize()
                    ) { idx ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            PdfPage(renderer, idx, mutex, targetW)
                        }
                    }
                    Row(Modifier.fillMaxSize()) {
                        Box(Modifier.weight(0.3f).fillMaxHeight().pointerInput(file, rtl) {
                            detectTapGestures {
                                val t = (pagerState.currentPage +
                                    if (rtl) 1 else -1)
                                    .coerceIn(0, maxOf(0, pageCount - 1))
                                scope.launch { pagerState.animateScrollToPage(t) }
                            }
                        })
                        Box(Modifier.weight(0.4f).fillMaxHeight().pointerInput(file) {
                            detectTapGestures { chromeVisible = !chromeVisible }
                        })
                        Box(Modifier.weight(0.3f).fillMaxHeight().pointerInput(file, rtl) {
                            detectTapGestures {
                                val t = (pagerState.currentPage +
                                    if (rtl) -1 else 1)
                                    .coerceIn(0, maxOf(0, pageCount - 1))
                                scope.launch { pagerState.animateScrollToPage(t) }
                            }
                        })
                    }
                }
            } else LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().pointerInput(file) {
                    detectTapGestures { offset ->
                        // Only the center area toggles chrome (same
                        // anti-mistouch rule as the online reader); a tap
                        // landing while still scrolling/flinging doesn't
                        // toggle either.
                        val inCenter = offset.x in size.width * 0.3f..size.width * 0.7f &&
                            offset.y in size.height / 3f..size.height * 2f / 3f
                        if (inCenter && !listState.isScrollInProgress) {
                            chromeVisible = !chromeVisible
                        }
                    }
                }
            ) {
                items(pageCount) { idx ->
                    PdfPage(renderer, idx, mutex, targetW)
                }
            }
        }

        ReaderDimOverlay()

        // Top chrome (overlay): shared translucent bar.
        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it },
            modifier = Modifier.align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.statusBars)
        ) {
            ReaderTopBar(
                title = pdfDisplayTitle(file),
                subtitle = if (curChapterIdx in chapters.indices)
                    chapters[curChapterIdx].title else "",
                pageText = if (pageCount > 0) "${currentPage + 1} / $pageCount" else "",
                onBack = onBack,
            ) { ReaderBrightnessButton() }
        }

        // Mode switch capsule in the bottom corner, same as online.
        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomEnd)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(end = 14.dp, bottom = 128.dp)
        ) {
            ReaderModeCapsules(
                mode = mode,
                onToggleMode = {
                    val target = currentPage
                    mode = if (mode == "page") "scroll" else "page"
                    Settings.updateDownloadedReaderMode(mode)
                    scope.launch {
                        runCatching {
                            if (mode == "page") pagerState.scrollToPage(target)
                            else listState.scrollToItem(target)
                        }
                    }
                },
                rtl = rtl,
                onToggleRtl = {
                    rtl = !rtl
                    Settings.updateDownloadedReaderRtl(rtl)
                },
            )
        }

        // Bottom chrome (overlay): progress slider + chapter stepping.
        if (pageCount > 0) AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn() + slideInVertically { it },
            exit = fadeOut() + slideOutVertically { it },
            modifier = Modifier.align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars)
        ) {
            ReaderBottomBar(
                pageNow = currentPage + 1,
                totalPages = pageCount,
                onSeek = { seekTo(it) },
                prevLabel = if (chapters.size > 1) "‹ 上一话" else null,
                onPrev = if (curChapterIdx > 0)
                    ({ seekTo(chapters[curChapterIdx - 1].startPage) }) else null,
                centerLabel = if (chapters.size > 1)
                    "目录 ${curChapterIdx + 1}/${chapters.size}" else null,
                onCenter = if (chapters.size > 1) ({ showChapters = true }) else null,
                nextLabel = if (chapters.size > 1) "下一话 ›" else null,
                onNext = if (curChapterIdx in 0 until chapters.size - 1)
                    ({ seekTo(chapters[curChapterIdx + 1].startPage) }) else null,
            )
        }

        if (showChapters && chapters.size > 1) {
            ReaderChapterSheet(
                title = "目录 · 共 ${chapters.size} 话",
                items = chapters.mapIndexed { idx, ch ->
                    val start = ch.startPage + 1
                    val end = if (ch.pageCount > 0) {
                        (ch.startPage + ch.pageCount).coerceAtMost(pageCount)
                    } else if (idx < chapters.lastIndex) {
                        chapters[idx + 1].startPage
                    } else pageCount
                    ch.title to "第 $start-$end 页"
                },
                currentIndex = curChapterIdx,
                onSelect = { idx ->
                    showChapters = false
                    seekTo(chapters[idx].startPage)
                },
                onDismiss = { showChapters = false }
            )
        }
    }
}

@Composable
private fun PdfPage(renderer: PdfRenderer, index: Int, mutex: Mutex, targetW: Int) {
    val bmp by produceState<Bitmap?>(null, renderer, index, targetW) {
        value = withContext(Dispatchers.IO) {
            mutex.withLock {
                runCatching {
                    renderer.openPage(index).use { page ->
                        val scale = targetW.toFloat() / page.width.toFloat()
                        val h = (page.height * scale).toInt().coerceAtLeast(1)
                        val b = Bitmap.createBitmap(targetW, h, Bitmap.Config.ARGB_8888)
                        b.eraseColor(AndroidColor.WHITE)
                        page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        b
                    }
                }.getOrNull()
            }
        }
    }
    val b = bmp
    if (b != null) {
        Image(
            b.asImageBitmap(), contentDescription = null,
            modifier = Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth
        )
    } else {
        Box(Modifier.fillMaxWidth().aspectRatio(0.72f).background(Color.DarkGray))
    }
}
