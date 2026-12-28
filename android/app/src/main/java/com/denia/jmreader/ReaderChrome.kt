package com.denia.jmreader

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * Shared reader chrome: one translucent rounded bar at the top and one at
 * the bottom, used by every reader (online, downloaded PDF, second source,
 * local imports) so they all look and behave the same.
 */
private val ReaderBarColor = Color(0xE0141418)
private val ReaderBarBorder = Color.White.copy(alpha = 0.14f)

/**
 * In-app brightness dimming: a black translucent layer over the pages
 * (under the chrome bars) whose alpha follows the brightness setting.
 * Works everywhere, including emulators where the window brightness
 * attribute has no effect. No clickable/pointerInput, so touches and
 * scroll gestures pass straight through to the content below.
 * Unset (-1) means no dimming.
 */
@Composable
fun ReaderDimOverlay() {
    val level = Settings.readerBrightness
    if (level < 0f) return
    val alpha = ((1f - level.coerceIn(0f, 1f)) * 0.75f).coerceIn(0f, 0.75f)
    if (alpha <= 0f) return
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = alpha)))
}

@Composable
fun ReaderTopBar(
    title: String,
    subtitle: String = "",
    pageText: String = "",
    onBack: () -> Unit,
    trailing: @Composable () -> Unit = {},
) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = ReaderBarColor,
            border = BorderStroke(1.dp, ReaderBarBorder),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "‹ 返回", color = Pink, fontSize = 14.sp,
                    modifier = Modifier.clickable { onBack() }.padding(end = 10.dp),
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        title, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                        color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitle.isNotEmpty()) {
                        Text(
                            subtitle, fontSize = 11.sp,
                            color = Color.White.copy(alpha = 0.55f),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (pageText.isNotEmpty()) {
                    Text(
                        pageText, fontSize = 12.sp,
                        color = Color.White.copy(alpha = 0.8f),
                        modifier = Modifier.padding(horizontal = 6.dp),
                    )
                }
                trailing()
            }
        }
    }
}

/**
 * Bottom bar: page counter + draggable progress slider on the first row;
 * when chapter labels are given, a second row splits into
 * previous / directory / next. A null handler renders its label dimmed
 * (or, for the directory slot, leaves the space empty).
 */
@Composable
fun ReaderBottomBar(
    pageNow: Int,
    totalPages: Int,
    onSeek: (Int) -> Unit,
    prevLabel: String? = null,
    onPrev: (() -> Unit)? = null,
    centerLabel: String? = null,
    onCenter: (() -> Unit)? = null,
    nextLabel: String? = null,
    onNext: (() -> Unit)? = null,
) {
    var dragValue by remember { mutableStateOf<Float?>(null) }
    val total = maxOf(1, totalPages)
    val shownPage = (dragValue?.roundToInt()?.plus(1) ?: pageNow).coerceIn(1, total)
    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = ReaderBarColor,
            border = BorderStroke(1.dp, ReaderBarBorder),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("$shownPage / $total", fontSize = 12.sp, color = Pink)
                    Spacer(Modifier.width(10.dp))
                    Slider(
                        value = dragValue ?: (pageNow - 1).coerceIn(0, total - 1).toFloat(),
                        onValueChange = { dragValue = it },
                        onValueChangeFinished = {
                            val target = (dragValue ?: 0f).roundToInt().coerceIn(0, total - 1)
                            dragValue = null
                            onSeek(target)
                        },
                        valueRange = 0f..maxOf(1, total - 1).toFloat(),
                        enabled = total > 1,
                        colors = SliderDefaults.colors(
                            thumbColor = Pink,
                            activeTrackColor = Pink,
                            inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                            disabledThumbColor = Pink.copy(alpha = 0.4f),
                            disabledActiveTrackColor = Pink.copy(alpha = 0.4f),
                            disabledInactiveTrackColor = Color.White.copy(alpha = 0.15f),
                        ),
                        modifier = Modifier.weight(1f),
                    )
                }
                if (prevLabel != null || centerLabel != null || nextLabel != null) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            prevLabel ?: "", fontSize = 13.sp,
                            color = if (onPrev != null) Color.White
                            else Color.White.copy(alpha = 0.3f),
                            textAlign = TextAlign.Start,
                            modifier = Modifier.weight(1f)
                                .then(if (onPrev != null) Modifier.clickable { onPrev() } else Modifier)
                                .padding(vertical = 4.dp),
                        )
                        Text(
                            centerLabel ?: "", fontSize = 13.sp, color = Color.White,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f)
                                .then(if (onCenter != null) Modifier.clickable { onCenter() } else Modifier)
                                .padding(vertical = 4.dp),
                        )
                        Text(
                            nextLabel ?: "", fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (onNext != null) Pink
                            else Pink.copy(alpha = 0.3f),
                            textAlign = TextAlign.End,
                            modifier = Modifier.weight(1f)
                                .then(if (onNext != null) Modifier.clickable { onNext() } else Modifier)
                                .padding(vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

/** Mode switch capsule for the bottom corner, same in every reader. */
@Composable
fun ReaderModeCapsules(
    mode: String,
    onToggleMode: () -> Unit,
    rtl: Boolean? = null,
    onToggleRtl: (() -> Unit)? = null,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (mode == "page" && rtl != null && onToggleRtl != null) {
            ReaderCapsule(if (rtl) "从右往左" else "从左往右", onToggleRtl)
        }
        ReaderCapsule(
            if (mode == "page") "翻页 · 切滚动" else "滚动 · 切翻页",
            onToggleMode,
        )
    }
}

@Composable
private fun ReaderCapsule(label: String, onClick: () -> Unit) {
    Text(
        label, color = Pink, fontSize = 10.sp,
        modifier = Modifier
            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(50))
            .border(0.5.dp, Pink.copy(alpha = 0.55f), RoundedCornerShape(50))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}
