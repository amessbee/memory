package com.mudassir.memory.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.systemGestureExclusion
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
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mudassir.memory.audio.Blocks
import com.mudassir.memory.audio.WaveData
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max

/**
 * Draws loudness as a simple line graph: one point per bucket, quiet at the bottom, loud at the top.
 * Each run of the same [labels] value (a speaker, background...) is drawn in its colour. Buckets with
 * peak < 0 (nothing recorded) break the line.
 */
internal fun DrawScope.drawLevelLine(
    peaks: FloatArray,
    labels: ByteArray?,
    top: Float,
    height: Float,
    strokeWidth: Float,
    isSelected: (x: Float) -> Boolean,
    colorFor: (label: Int, selected: Boolean) -> Color,
) {
    val n = peaks.size
    if (n == 0) return
    val bucket = size.width / n
    val bottom = top + height - strokeWidth / 2
    val usable = height - strokeWidth
    val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
    fun x(i: Int) = (i + 0.5f) * bucket
    fun y(i: Int) = bottom - peaks[i].coerceIn(0f, 1f) * usable
    fun label(i: Int) = if (labels != null && i < labels.size) labels[i].toInt() and 0xFF else 0

    var i = 0
    while (i < n) {
        if (peaks[i] < 0f) {
            i++
            continue
        }
        val runLabel = label(i)
        val selected = isSelected(x(i))
        var j = i
        while (j + 1 < n && peaks[j + 1] >= 0f && label(j + 1) == runLabel && isSelected(x(j + 1)) == selected) j++
        val path = Path()
        val joinsPrevious = i > 0 && peaks[i - 1] >= 0f
        if (joinsPrevious) {
            path.moveTo(x(i - 1), y(i - 1))
            path.lineTo(x(i), y(i))
        } else {
            path.moveTo(x(i), y(i))
        }
        for (k in i + 1..j) path.lineTo(x(k), y(k))
        if (i == j && !joinsPrevious) path.lineTo(x(i) + bucket / 2, y(i)) // a lone point still shows
        drawPath(path, colorFor(runLabel, selected), style = stroke)
        i = j + 1
    }
}

private val TICK_STEPS = longArrayOf(
    1_000, 2_000, 5_000, 10_000, 15_000, 30_000,
    60_000, 120_000, 300_000, 600_000, 900_000, 1_800_000, 3_600_000,
)

private fun tickStep(spanMs: Long, maxTicks: Int): Long =
    TICK_STEPS.firstOrNull { spanMs / it <= maxTicks } ?: TICK_STEPS.last()

/** First tick at or after [fromMs], aligned to the local wall clock (or to 0 for times within a clip). */
private fun firstTick(fromMs: Long, step: Long, clock: Boolean): Long {
    val offset = if (clock) TimeZone.getDefault().getOffset(fromMs).toLong() else 0L
    val aligned = Math.floorDiv(fromMs + offset, step) * step - offset
    return if (aligned < fromMs) aligned + step else aligned
}

private const val LABEL_GAP_PX = 3f

/**
 * Left edge for a tick label [textWidth] wide: just right of the tick at [x], or just left of it
 * when it would run past [canvasWidth]. Null when it fits on neither side.
 */
internal fun tickLabelLeft(x: Float, textWidth: Float, canvasWidth: Float): Float? = when {
    x + LABEL_GAP_PX + textWidth <= canvasWidth -> x + LABEL_GAP_PX
    x - LABEL_GAP_PX - textWidth >= 0f -> x - LABEL_GAP_PX - textWidth
    else -> null
}

/**
 * Draws a label next to the tick at [x]. The text is measured first because
 * `drawText(measurer, text, topLeft)` sizes it to the room right of `topLeft` and throws when that
 * room is negative, which crashed the app whenever a tick was in the last few pixels.
 */
private fun DrawScope.drawTickLabel(measurer: TextMeasurer, text: String, x: Float, style: TextStyle): Float? {
    val layout = measurer.measure(text, style)
    val left = tickLabelLeft(x, layout.size.width.toFloat(), size.width) ?: return null
    drawText(layout, topLeft = Offset(left, 0f))
    return left + layout.size.width // right edge, so the next label can keep clear of it
}

/** Diagonal hatching over [x0, x1), for time where nothing was recorded. */
private fun DrawScope.drawHatch(x0: Float, x1: Float, top: Float, height: Float, color: Color, spacing: Float) {
    if (x1 <= x0) return
    clipRect(left = x0, top = top, right = x1, bottom = top + height) {
        var x = x0 - height
        while (x < x1) {
            drawLine(color, Offset(x, top + height), Offset(x + height, top), strokeWidth = 1f)
            x += spacing
        }
    }
}

private enum class Drag { Undecided, Start, End, Pan, Zoom }

/**
 * Zoomed waveform. Drag a handle to move the start/end of the selection, drag elsewhere to scroll,
 * pinch to zoom, tap to listen from that point.
 */
@Composable
fun DetailWaveform(
    data: WaveData,
    viewStart: Long,
    viewEnd: Long,
    selStart: Long,
    selEnd: Long,
    playheadMs: Long?,
    savedRanges: List<LongRange>,
    tickLabel: (timeMs: Long, seconds: Boolean) -> String,
    clockTicks: Boolean,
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
    val bucketPx = with(density) { 3.dp.toPx() }
    val buckets = if (widthPx > 0) (widthPx / bucketPx).toInt().coerceAtLeast(1) else 0
    val peaks = remember(data, viewStart, viewEnd, buckets) { data.peaks(viewStart, viewEnd, buckets) }
    val labels = remember(data, viewStart, viewEnd, buckets) { data.labels(viewStart, viewEnd, buckets) }
    val gaps = remember(data, viewStart, viewEnd) { data.gaps(viewStart, viewEnd) }
    val labelStyle = TextStyle(color = colors.onSurfaceVariant, fontSize = 10.sp)
    val gapStyle = TextStyle(color = colors.onSurfaceVariant, fontSize = 12.sp)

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
            // A handle at the screen edge must be draggable, not start Android's back swipe.
            .systemGestureExclusion()
            // Kept as a texture and redrawn only when the waveform changes, not with every frame of the screen.
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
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
        val span = (viewEnd - viewStart).coerceAtLeast(1L).toFloat()
        fun x(t: Long): Float = (t - viewStart) / span * w

        drawRect(colors.surfaceVariant, topLeft = Offset(0f, waveTop), size = Size(w, waveHeight))

        // Time when nothing was recorded: hatched, and labelled where there's room.
        for (gap in gaps) {
            val gx0 = x(gap.first).coerceAtLeast(0f)
            val gx1 = x(gap.last).coerceAtMost(w)
            drawRect(colors.surface, topLeft = Offset(gx0, waveTop), size = Size(gx1 - gx0, waveHeight))
            drawHatch(gx0, gx1, waveTop, waveHeight, colors.outlineVariant, 8.dp.toPx())
            val text = textMeasurer.measure("Not recording", gapStyle)
            if (gx1 - gx0 > text.size.width + 12.dp.toPx()) {
                val cx = (gx0 + gx1 - text.size.width) / 2
                drawRect(colors.surface, topLeft = Offset(cx - 4.dp.toPx(), waveTop + (waveHeight - text.size.height) / 2), size = Size(text.size.width + 8.dp.toPx(), text.size.height.toFloat()))
                drawText(text, topLeft = Offset(cx, waveTop + (waveHeight - text.size.height) / 2))
            }
        }

        val sx = x(selStart)
        val ex = x(selEnd)
        drawRect(colors.primary.copy(alpha = 0.16f), topLeft = Offset(sx, waveTop), size = Size(ex - sx, waveHeight))

        val step = tickStep(viewEnd - viewStart, 4)
        val showSeconds = step < 60_000
        var t = firstTick(viewStart, step, clockTicks)
        while (t < viewEnd) {
            val tx = x(t)
            drawLine(colors.outlineVariant, Offset(tx, waveTop), Offset(tx, waveBottom), strokeWidth = 1f)
            drawTickLabel(textMeasurer, tickLabel(t, showSeconds), tx, labelStyle)
            t += step
        }

        drawLevelLine(
            peaks = peaks,
            labels = labels,
            top = waveTop + 4.dp.toPx(),
            height = waveHeight - 8.dp.toPx(),
            strokeWidth = 2.dp.toPx(),
            isSelected = { it in sx..ex },
            colorFor = { label, selected -> SpeakerPalette.colorFor(label, selected, colors) },
        )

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
    data: WaveData,
    from: Long,
    to: Long,
    viewStart: Long,
    viewEnd: Long,
    selStart: Long,
    selEnd: Long,
    /** Draws a line at each clock-aligned block boundary, or none when null. */
    blockMs: Long?,
    savedRanges: List<LongRange>,
    tickLabel: (timeMs: Long) -> String,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    var widthPx by remember { mutableIntStateOf(0) }
    val buckets = if (widthPx > 0) (widthPx / with(density) { 2.dp.toPx() }).toInt().coerceAtLeast(1) else 0
    val peaks = remember(data, from, to, buckets) { data.peaks(from, to, buckets) }
    val labels = remember(data, from, to, buckets) { data.labels(from, to, buckets) }
    val gaps = remember(data, from, to) { data.gaps(from, to) }
    val labelStyle = TextStyle(color = colors.onSurfaceVariant, fontSize = 10.sp)

    val range by rememberUpdatedState(from to to)
    val seek by rememberUpdatedState(onSeek)
    fun timeAt(x: Float, width: Int): Long =
        range.first + ((x / width.coerceAtLeast(1)) * (range.second - range.first)).toLong()

    Box(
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
        // The whole buffer, cached as a texture: it only changes when the timeline does (once a second),
        // not while the view is dragged around, which only moves the overlay below.
        Canvas(
            Modifier
                .matchParentSize()
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
        ) {
            val w = size.width
            val h = size.height
            val top = 14.dp.toPx()
            val barsHeight = h - top
            val span = (to - from).coerceAtLeast(1L).toFloat()
            fun x(t: Long): Float = (t - from) / span * w

            drawRect(colors.surfaceVariant.copy(alpha = 0.6f), topLeft = Offset(0f, top), size = Size(w, barsHeight))
            for (gap in gaps) {
                val gx0 = x(gap.first)
                val gx1 = x(gap.last)
                drawRect(colors.surface, topLeft = Offset(gx0, top), size = Size(gx1 - gx0, barsHeight))
                drawHatch(gx0, gx1, top, barsHeight, colors.outlineVariant, 6.dp.toPx())
            }

            drawLevelLine(
                peaks = peaks,
                labels = labels,
                top = top + 2.dp.toPx(),
                height = barsHeight - 4.dp.toPx(),
                strokeWidth = 1.5.dp.toPx(),
                isSelected = { false },
                colorFor = { label, _ ->
                    if (label == 0) colors.onSurfaceVariant.copy(alpha = 0.75f) else SpeakerPalette.colorFor(label, true, colors)
                },
            )

            // Start label, then block boundaries: a line each while they're far enough apart to tell apart,
            // and a label wherever it doesn't run into the one before (the buffer can span many hours).
            var labelsEnd = drawTickLabel(textMeasurer, tickLabel(from), 0f, labelStyle) ?: 0f
            if (blockMs != null) {
                val boundaryPx = blockMs / span * w
                var boundary = Blocks.start(Blocks.index(from, blockMs) + 1, blockMs)
                while (boundary < to) {
                    val bx = x(boundary)
                    if (boundaryPx >= 4.dp.toPx()) drawLine(colors.outline, Offset(bx, top), Offset(bx, h), strokeWidth = 1.5f)
                    val text = tickLabel(boundary)
                    val left = tickLabelLeft(bx, textMeasurer.measure(text, labelStyle).size.width.toFloat(), w)
                    if (left != null && left > labelsEnd + 6.dp.toPx()) {
                        labelsEnd = drawTickLabel(textMeasurer, text, bx, labelStyle) ?: labelsEnd
                    }
                    boundary += blockMs
                }
            } else {
                // Within a clip: its length at the far end.
                val text = tickLabel(to)
                val width = textMeasurer.measure(text, labelStyle).size.width.toFloat()
                if (w - width > labelsEnd + 6.dp.toPx()) drawTickLabel(textMeasurer, text, w, labelStyle)
            }

            for (saved in savedRanges) {
                if (saved.last < from || saved.first > to) continue
                val a = x(saved.first)
                drawRect(colors.tertiary, topLeft = Offset(a, top), size = Size(max(2f, x(saved.last) - a), 3.dp.toPx()))
            }
        }

        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            val top = 14.dp.toPx()
            val barsHeight = h - top
            val span = (to - from).coerceAtLeast(1L).toFloat()
            fun x(t: Long): Float = (t - from) / span * w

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
}
