package com.mudassir.memory.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong

class SegmentLevels(val startMs: Long, val frameMs: Double, val levels: ByteArray) {
    val endMs: Long = startMs + (levels.size * frameMs).roundToLong()
}

/** Snapshot of everything in the rolling buffer, with loudness for drawing waveforms. */
class Timeline(val segments: List<SegmentLevels>) {
    val isEmpty: Boolean get() = segments.isEmpty()
    val startMs: Long = segments.minOfOrNull { it.startMs } ?: 0L
    val endMs: Long = segments.maxOfOrNull { it.endMs } ?: 0L
    val durationMs: Long get() = endMs - startMs

    /** Peak loudness (0..1) per bucket across [fromMs, toMs); -1 where nothing was recorded. */
    fun peaks(fromMs: Long, toMs: Long, buckets: Int): FloatArray {
        val out = FloatArray(buckets.coerceAtLeast(0)) { -1f }
        if (buckets <= 0 || toMs <= fromMs) return out
        val span = (toMs - fromMs).toDouble() / buckets
        for (seg in segments) {
            if (seg.endMs <= fromMs || seg.startMs >= toMs || seg.levels.isEmpty()) continue
            val firstBucket = floor((seg.startMs - fromMs) / span).toInt().coerceIn(0, buckets - 1)
            val lastBucket = ceil((seg.endMs - fromMs) / span).toInt().coerceIn(0, buckets)
            for (b in firstBucket until lastBucket) {
                val t0 = fromMs + b * span
                val i0 = floor((t0 - seg.startMs) / seg.frameMs).toInt().coerceAtLeast(0)
                if (i0 >= seg.levels.size) break
                val i1 = ceil((t0 + span - seg.startMs) / seg.frameMs).toInt().coerceIn(i0 + 1, seg.levels.size)
                var peak = 0
                for (i in i0 until i1) {
                    val v = seg.levels[i].toInt() and 0xFF
                    if (v > peak) peak = v
                }
                val value = peak / 255f
                if (value > out[b]) out[b] = value
            }
        }
        return out
    }

    companion object {
        val EMPTY = Timeline(emptyList())

        fun load(store: SegmentStore): Timeline = Timeline(
            store.list().mapNotNull { segment ->
                val levels = runCatching { segment.levelFile.readBytes() }.getOrNull()
                if (levels == null || levels.isEmpty()) null
                else SegmentLevels(segment.startMs, segment.frameMs, levels)
            },
        )
    }
}

/** Time ranges saved during this run of the app, drawn as markers on the waveform. */
object SavedRanges {
    private val _ranges = MutableStateFlow<List<LongRange>>(emptyList())
    val ranges: StateFlow<List<LongRange>> = _ranges

    fun add(fromMs: Long, toMs: Long) {
        // listOf(): a LongRange is itself Iterable<Long>, so `list + range` would add every number.
        _ranges.update { it + listOf(fromMs..toMs) }
    }
}
