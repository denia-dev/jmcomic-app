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
    var sliderValue by remember(file) { mutableFloatStateOf(initialPage.toFloat()) }
    var sliderDragging by remember(file) { mutableStateOf(false) }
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

    // Keep the slider glued to the reading position except while the
    // user is dragging it (iOS: onChange syncs unless sliderEditing).
    LaunchedEffect(currentPage, sliderDragging) {
        if (!sliderDragging) sliderValue = currentPage.toFloat()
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

        // Top chrome (overlay): back / title / page count / controls.
        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it },
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Column(
                Modifier.fillMaxWidth().background(
                    Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = 0.75f), Color.Transparent))
                ).windowInsetsPadding(WindowInsets.statusBars)
            ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onBack) {
                    Text("‹ 返回", color = Pink, fontSize = 15.sp)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        pdfDisplayTitle(file), fontSize = 14.sp,
                        fontWeight = FontWeight.Bold, color = Color.White,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    if (curChapterIdx in chapters.indices) {
                        Text(
                            chapters[curChapterIdx].title, fontSize = 11.sp,
                            color = Color.White.copy(alpha = 0.65f),
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (pageCount > 0) {
                    Text(
                        "${currentPage + 1} / $pageCount", fontSize = 12.sp,
                        color = Color.White.copy(alpha = 0.8f)
                    )
                }
                ReaderBrightnessButton()
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = {
                    val target = currentPage
                    mode = if (mode == "page") "scroll" else "page"
                    Settings.updateDownloadedReaderMode(mode)
                    scope.launch {
                        if (mode == "page") pagerState.scrollToPage(target)
                        else listState.scrollToItem(target)
                    }
                }) {
                    Text(
                        if (mode == "page") "翻页模式 · 切回滚动" else "滚动模式 · 切到翻页",
                        color = Pink, fontSize = 12.sp)
                }
                if (chapters.size > 1) {
                    TextButton(onClick = { showChapters = true }) {
                        Text("目录", color = Pink, fontSize = 12.sp)
                    }
                }
                Spacer(Modifier.weight(1f))
                if (mode == "page") {
                    TextButton(onClick = {
                        rtl = !rtl
                        Settings.updateDownloadedReaderRtl(rtl)
                    }) {
                        Text(
                            if (rtl) "方向：从右往左" else "方向：从左往右",
                            color = Pink, fontSize = 12.sp
                        )
                    }
                }
            }
            }
        }

        // Bottom chrome (overlay): page count + jump slider. The jump
        // lands on release, like iOS (slider editing end -> go to page).
        if (pageCount > 1) AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn() + slideInVertically { it },
            exit = fadeOut() + slideOutVertically { it },
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Row(
                Modifier.fillMaxWidth().background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f)))
                ).windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "${sliderValue.roundToInt() + 1} / $pageCount",
                    fontSize = 13.sp, color = Pink
                )
                Spacer(Modifier.width(12.dp))
                Slider(
                    value = sliderValue,
                    onValueChange = { sliderDragging = true; sliderValue = it },
                    onValueChangeFinished = {
                        sliderDragging = false
                        val target = sliderValue.roundToInt()
                            .coerceIn(0, pageCount - 1)
                        scope.launch {
                            if (mode == "page") pagerState.animateScrollToPage(target)
                            else listState.scrollToItem(target)
                        }
                    },
                    valueRange = 0f..(pageCount - 1).toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = Pink, activeTrackColor = Pink),
                    modifier = Modifier.weight(1f)
                )
            }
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
                    val target = chapters[idx].startPage.coerceIn(0, maxOf(0, pageCount - 1))
                    scope.launch {
                        if (mode == "page") pagerState.scrollToPage(target)
                        else listState.scrollToItem(target)
                    }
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
