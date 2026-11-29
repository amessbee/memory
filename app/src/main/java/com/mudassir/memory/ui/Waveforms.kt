package com.mudassir.memory.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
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
import com.mudassir.memory.audio.Timeline
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max

/**
 * Draws the waveform as smooth mirrored curves, one per run of the same [labels] value (a speaker,
 * background, ...), so each voice reads as its own coloured shape. Buckets with peak < 0 (nothing
 * recorded) are left empty.
 */
private fun DrawScope.drawVoiceCurves(
    peaks: FloatArray,
    labels: ByteArray,
    top: Float,
    height: Float,
    isSelected: (x: Float) -> Boolean,
    colorFor: (label: Int, selected: Boolean) -> Color,
) {
    val n = peaks.size
    if (n == 0) return
    val bucket = size.width / n
    val mid = top + height / 2
    val maxHalf = (height - 6f) / 2
    fun half(i: Int) = max(1f, peaks[i] * maxHalf)
    fun centre(i: Int) = (i + 0.5f) * bucket
    fun label(i: Int) = if (i < labels.size) labels[i].toInt() and 0xFF else 0

    var i = 0
    while (i < n) {
        if (peaks[i] < 0f) {
            i++
            continue
        }
        val runLabel = label(i)
        val selected = isSelected(centre(i))
        var j = i
        while (j + 1 < n && peaks[j + 1] >= 0f && label(j + 1) == runLabel && isSelected(centre(j + 1)) == selected) j++

        val x0 = i * bucket
        val x1 = (j + 1) * bucket
        val path = Path()
        // Top edge, left to right: quadratic curves through the bucket centres.
        path.moveTo(x0, mid - half(i))
        for (k in i..j) {
            val endX = if (k < j) (centre(k) + centre(k + 1)) / 2 else x1
            val endY = if (k < j) mid - (half(k) + half(k + 1)) / 2 else mid - half(k)
            path.quadraticTo(centre(k), mid - half(k), endX, endY)
        }
        // Bottom edge, right to left: the mirror image.
        path.lineTo(x1, mid + half(j))
        for (k in j downTo i) {
            val endX = if (k > i) (centre(k) + centre(k - 1)) / 2 else x0
            val endY = if (k > i) mid + (half(k) + half(k - 1)) / 2 else mid + half(k)
            path.quadraticTo(centre(k), mid + half(k), endX, endY)
        }
        path.close()
        drawPath(path, colorFor(runLabel, selected))
        i = j + 1
    }
}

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
    val bucketPx = with(density) { 2.dp.toPx() }
    val buckets = if (widthPx > 0) (widthPx / bucketPx).toInt().coerceAtLeast(1) else 0
    val peaks = remember(timeline, viewStart, viewEnd, buckets) { timeline.peaks(viewStart, viewEnd, buckets) }
    val labels = remember(timeline, viewStart, viewEnd, buckets) { timeline.labels(viewStart, viewEnd, buckets) }
    val gaps = remember(timeline, viewStart, viewEnd) { timeline.gaps(viewStart, viewEnd) }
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
        var t = firstTick(viewStart, step)
        while (t < viewEnd) {
            val tx = x(t)
            drawLine(colors.outlineVariant, Offset(tx, waveTop), Offset(tx, waveBottom), strokeWidth = 1f)
            drawTickLabel(textMeasurer, formatter.tick(t, showSeconds), tx, labelStyle)
            t += step
        }

        drawVoiceCurves(
            peaks = peaks,
            labels = labels,
            top = waveTop,
            height = waveHeight,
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
    val labels = remember(timeline, buckets) { timeline.labels(from, to, buckets) }
    val gaps = remember(timeline) { timeline.gaps(from, to) }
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
            val mid = top + barsHeight / 2
            val span = (to - from).coerceAtLeast(1L).toFloat()
            fun x(t: Long): Float = (t - from) / span * w

            drawRect(colors.surfaceVariant.copy(alpha = 0.6f), topLeft = Offset(0f, top), size = Size(w, barsHeight))
            for (gap in gaps) {
                val gx0 = x(gap.first)
                val gx1 = x(gap.last)
                drawRect(colors.surface, topLeft = Offset(gx0, top), size = Size(gx1 - gx0, barsHeight))
                drawHatch(gx0, gx1, top, barsHeight, colors.outlineVariant, 6.dp.toPx())
            }

            if (peaks.isNotEmpty()) {
                val barWidth = w / peaks.size
                for (i in peaks.indices) {
                    val v = peaks[i]
                    if (v < 0f) continue
                    val cx = (i + 0.5f) * barWidth
                    val barHeight = max(1.5f, v * (barsHeight - 4f))
                    val label = labels.getOrElse(i) { 0 }.toInt() and 0xFF
                    drawLine(
                        if (label == 0) colors.onSurfaceVariant.copy(alpha = 0.6f) else SpeakerPalette.colorFor(label, false, colors),
                        Offset(cx, mid - barHeight / 2),
                        Offset(cx, mid + barHeight / 2),
                        strokeWidth = barWidth * 0.7f,
                    )
                }
            }

            // Start label, then block boundaries: a line each while they're far enough apart to tell apart,
            // and a label wherever it doesn't run into the one before (the buffer can span many hours).
            var labelsEnd = drawTickLabel(textMeasurer, formatter.tick(from, false), 0f, labelStyle) ?: 0f
            val boundaryPx = blockMs / span * w
            var boundary = Blocks.start(Blocks.index(from, blockMs) + 1, blockMs)
            while (boundary < to) {
                val bx = x(boundary)
                if (boundaryPx >= 4.dp.toPx()) drawLine(colors.outline, Offset(bx, top), Offset(bx, h), strokeWidth = 1.5f)
                val text = formatter.tick(boundary, false)
                val left = tickLabelLeft(bx, textMeasurer.measure(text, labelStyle).size.width.toFloat(), w)
                if (left != null && left > labelsEnd + 6.dp.toPx()) {
                    labelsEnd = drawTickLabel(textMeasurer, text, bx, labelStyle) ?: labelsEnd
                }
                boundary += blockMs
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
