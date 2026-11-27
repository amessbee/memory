package com.mudassir.memory.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mudassir.memory.audio.Blocks
import com.mudassir.memory.audio.Timeline
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max

private val TICK_STEPS = longArrayOf(
    1_000, 2_000, 5_000, 10_000, 15_000, 30_000,
    60_000, 120_000, 300_000, 600_000, 900_000, 1_800_000, 3_600_000,
)

private fun tickStep(spanMs: Long, maxTicks: Int): Long =
    TICK_STEPS.firstOrNull { spanMs / it <= maxTicks } ?: TICK_STEPS.last()

/** First tick at or after [fromMs], aligned to the local wall clock. */
private fun firstTick(fromMs: Long, step: Long): Long {
    val offset = TimeZone.getDefault().getOffset(fromMs).toLong()
    val aligned = Math.floorDiv(fromMs + offset, step) * step - offset
    return if (aligned < fromMs) aligned + step else aligned
}

private enum class Drag { Undecided, Start, End, Pan, Zoom }

/**
 * Zoomed waveform. Drag a handle to move the start/end of the selection, drag elsewhere to scroll,
 * pinch to zoom, tap to listen from that point.
 */
@Composable
fun DetailWaveform(
    timeline: Timeline,
    viewStart: Long,
    viewEnd: Long,
    selStart: Long,
    selEnd: Long,
    playheadMs: Long?,
    savedRanges: List<LongRange>,
    formatter: TimeFormatter,
    onPan: (Long) -> Unit,
    onZoom: (Float, Long) -> Unit,
    onSelectionStart: (Long) -> Unit,
    onSelectionEnd: (Long) -> Unit,
    onTap: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    var widthPx by remember { mutableIntStateOf(0) }
    val barPx = with(density) { 3.dp.toPx() }
    val buckets = if (widthPx > 0) (widthPx / barPx).toInt().coerceAtLeast(1) else 0
    val peaks = remember(timeline, viewStart, viewEnd, buckets) { timeline.peaks(viewStart, viewEnd, buckets) }
    val labelStyle = TextStyle(color = colors.onSurfaceVariant, fontSize = 10.sp)

    val view by rememberUpdatedState(viewStart to viewEnd)
    val selection by rememberUpdatedState(selStart to selEnd)
    val panCallback by rememberUpdatedState(onPan)
    val zoomCallback by rememberUpdatedState(onZoom)
    val startCallback by rememberUpdatedState(onSelectionStart)
    val endCallback by rememberUpdatedState(onSelectionEnd)
    val tapCallback by rememberUpdatedState(onTap)

    Canvas(
        modifier
            .clipToBounds()
            .onSizeChanged { widthPx = it.width }
            .pointerInput(Unit) {
                val grab = 28.dp.toPx()
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val width = size.width.toFloat().coerceAtLeast(1f)
                    fun msPerPx(): Double = (view.second - view.first).toDouble() / width
                    fun timeAt(x: Float): Long = view.first + (x * msPerPx()).toLong()
                    fun xAt(t: Long): Float = ((t - view.first) / msPerPx()).toFloat()

                    val toStart = abs(down.position.x - xAt(selection.first))
                    val toEnd = abs(down.position.x - xAt(selection.second))
                    var mode = when {
                        toStart <= grab && toStart <= toEnd -> Drag.Start
                        toEnd <= grab -> Drag.End
                        else -> Drag.Undecided
                    }
                    // Keep the handle where it was relative to the finger instead of jumping.
                    val grabOffset = when (mode) {
                        Drag.Start -> xAt(selection.first) - down.position.x
                        Drag.End -> xAt(selection.second) - down.position.x
                        else -> 0f
                    }
                    var moved = false
                    var cancelled = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size > 1) {
                            mode = Drag.Zoom
                            moved = true
                            val zoom = event.calculateZoom()
                            val centroid = event.calculateCentroid(useCurrent = true)
                            if (zoom != 1f && centroid.isSpecified) zoomCallback(zoom, timeAt(centroid.x))
                            val pan = event.calculatePan()
                            if (pan.x != 0f) panCallback(-(pan.x * msPerPx()).toLong())
                            event.changes.forEach { it.consume() }
                            continue
                        }
                        val change = pressed.first()
                        when (mode) {
                            Drag.Start, Drag.End -> {
                                if (!moved && abs(change.position.x - down.position.x) < slop / 2) continue
                                moved = true
                                val t = timeAt(change.position.x + grabOffset)
                                if (mode == Drag.Start) startCallback(t) else endCallback(t)
                                change.consume()
                            }
                            Drag.Undecided -> {
                                val dx = change.position.x - down.position.x
                                val dy = change.position.y - down.position.y
                                if (abs(dx) > slop || abs(dy) > slop) {
                                    if (abs(dy) > abs(dx)) {
                                        cancelled = true // vertical: let the page scroll
                                        break
                                    }
                                    mode = Drag.Pan
                                    moved = true
                                    change.consume()
                                }
                            }
                            Drag.Pan -> {
                                val dx = change.position.x - change.previousPosition.x
                                if (dx != 0f) panCallback(-(dx * msPerPx()).toLong())
                                change.consume()
                            }
                            Drag.Zoom -> change.consume()
                        }
                    }
                    if (!moved && !cancelled) tapCallback(timeAt(down.position.x))
                }
            },
    ) {
        val w = size.width
        val h = size.height
        val labelHeight = 16.dp.toPx()
        val knobRadius = 8.dp.toPx()
        val waveTop = labelHeight
        val waveBottom = h - knobRadius * 2 - 2.dp.toPx()
        val waveHeight = waveBottom - waveTop
        val mid = waveTop + waveHeight / 2
        val span = (viewEnd - viewStart).coerceAtLeast(1L).toFloat()
        fun x(t: Long): Float = (t - viewStart) / span * w

        drawRect(colors.surfaceVariant, topLeft = Offset(0f, waveTop), size = Size(w, waveHeight))

        val sx = x(selStart)
        val ex = x(selEnd)
        drawRect(colors.primary.copy(alpha = 0.16f), topLeft = Offset(sx, waveTop), size = Size(ex - sx, waveHeight))

        val step = tickStep(viewEnd - viewStart, 4)
        val showSeconds = step < 60_000
        var t = firstTick(viewStart, step)
        while (t < viewEnd) {
            val tx = x(t)
            drawLine(colors.outlineVariant, Offset(tx, waveTop), Offset(tx, waveBottom), strokeWidth = 1f)
            drawText(textMeasurer, formatter.tick(t, showSeconds), topLeft = Offset(tx + 3f, 0f), style = labelStyle)
            t += step
        }

        if (peaks.isNotEmpty()) {
            val barWidth = w / peaks.size
            val inactive = colors.onSurfaceVariant.copy(alpha = 0.55f)
            for (i in peaks.indices) {
                val v = peaks[i]
                if (v < 0f) continue
                val cx = (i + 0.5f) * barWidth
                val barHeight = max(2f, v * (waveHeight - 6f))
                drawLine(
                    color = if (cx in sx..ex) colors.primary else inactive,
                    start = Offset(cx, mid - barHeight / 2),
                    end = Offset(cx, mid + barHeight / 2),
                    strokeWidth = barWidth * 0.6f,
                    cap = StrokeCap.Round,
                )
            }
        }

        val markerHeight = 4.dp.toPx()
        for (range in savedRanges) {
            if (range.last < viewStart || range.first > viewEnd) continue
            val a = x(range.first).coerceAtLeast(0f)
            val b = x(range.last).coerceAtMost(w)
            drawRect(colors.tertiary, topLeft = Offset(a, waveTop), size = Size(b - a, markerHeight))
        }

        for (hx in floatArrayOf(sx, ex)) {
            drawLine(colors.primary, Offset(hx, waveTop), Offset(hx, waveBottom), strokeWidth = 2.dp.toPx())
            drawCircle(colors.primary, radius = knobRadius, center = Offset(hx, waveBottom + knobRadius))
        }

        if (playheadMs != null && playheadMs in viewStart..viewEnd) {
            val px = x(playheadMs)
            drawLine(colors.error, Offset(px, waveTop), Offset(px, waveBottom), strokeWidth = 2.dp.toPx())
        }
    }
}

/** Whole buffer at a glance. Shows block boundaries and the zoomed window; tap or drag to jump. */
@Composable
fun OverviewStrip(
    timeline: Timeline,
    viewStart: Long,
    viewEnd: Long,
    selStart: Long,
    selEnd: Long,
    blockMs: Long,
    savedRanges: List<LongRange>,
    formatter: TimeFormatter,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    var widthPx by remember { mutableIntStateOf(0) }
    val from = timeline.startMs
    val to = max(timeline.endMs, timeline.startMs + 60_000)
    val buckets = if (widthPx > 0) (widthPx / with(density) { 2.dp.toPx() }).toInt().coerceAtLeast(1) else 0
    val peaks = remember(timeline, buckets) { timeline.peaks(from, to, buckets) }
    val labelStyle = TextStyle(color = colors.onSurfaceVariant, fontSize = 10.sp)

    val range by rememberUpdatedState(from to to)
    val seek by rememberUpdatedState(onSeek)
    fun timeAt(x: Float, width: Int): Long =
        range.first + ((x / width.coerceAtLeast(1)) * (range.second - range.first)).toLong()

    Canvas(
        modifier
            .clipToBounds()
            .onSizeChanged { widthPx = it.width }
            .pointerInput(Unit) { detectTapGestures { seek(timeAt(it.x, size.width)) } }
            .pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ ->
                    change.consume()
                    seek(timeAt(change.position.x, size.width))
                }
            },
    ) {
        val w = size.width
        val h = size.height
        val labelHeight = 14.dp.toPx()
        val top = labelHeight
        val barsHeight = h - top
        val mid = top + barsHeight / 2
        val span = (to - from).coerceAtLeast(1L).toFloat()
        fun x(t: Long): Float = (t - from) / span * w

        drawRect(colors.surfaceVariant.copy(alpha = 0.6f), topLeft = Offset(0f, top), size = Size(w, barsHeight))

        if (peaks.isNotEmpty()) {
            val barWidth = w / peaks.size
            for (i in peaks.indices) {
                val v = peaks[i]
                if (v < 0f) continue
                val cx = (i + 0.5f) * barWidth
                val barHeight = max(1.5f, v * (barsHeight - 4f))
                drawLine(
                    colors.onSurfaceVariant.copy(alpha = 0.6f),
                    Offset(cx, mid - barHeight / 2),
                    Offset(cx, mid + barHeight / 2),
                    strokeWidth = barWidth * 0.7f,
                )
            }
        }

        // Start label, then one label per block boundary.
        drawText(textMeasurer, formatter.tick(from, false), topLeft = Offset(2f, 0f), style = labelStyle)
        var boundary = Blocks.start(Blocks.index(from, blockMs) + 1, blockMs)
        while (boundary < to) {
            val bx = x(boundary)
            drawLine(colors.outline, Offset(bx, top), Offset(bx, h), strokeWidth = 1.5f)
            if (bx > 40.dp.toPx()) {
                drawText(textMeasurer, formatter.tick(boundary, false), topLeft = Offset(bx + 3f, 0f), style = labelStyle)
            }
            boundary += blockMs
        }

        for (saved in savedRanges) {
            if (saved.last < from || saved.first > to) continue
            val a = x(saved.first)
            drawRect(colors.tertiary, topLeft = Offset(a, top), size = Size(max(2f, x(saved.last) - a), 3.dp.toPx()))
        }

        val sx = x(selStart)
        drawRect(
            colors.primary.copy(alpha = 0.45f),
            topLeft = Offset(sx, h - 5.dp.toPx()),
            size = Size(max(2f, x(selEnd) - sx), 5.dp.toPx()),
        )

        val vx = x(viewStart)
        val vw = max(3.dp.toPx(), x(viewEnd) - vx)
        drawRect(colors.primary.copy(alpha = 0.12f), topLeft = Offset(vx, top), size = Size(vw, barsHeight))
        drawRect(colors.primary, topLeft = Offset(vx, top), size = Size(vw, barsHeight), style = Stroke(width = 1.5.dp.toPx()))
    }
}
