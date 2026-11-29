package com.mudassir.memory.audio

import com.mudassir.memory.ml.SpeakerLabels
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong

class SegmentLevels(
    val startMs: Long,
    val frameMs: Double,
    val levels: ByteArray,
    /** [SpeakerLabels] per frame, or null if this audio was never analysed. May be shorter than [levels]. */
    val speakers: ByteArray? = null,
) {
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
        forEachBucket(fromMs, toMs, buckets) { seg, b, i0, i1 ->
            var peak = 0
            for (i in i0 until i1) {
                val v = seg.levels[i].toInt() and 0xFF
                if (v > peak) peak = v
            }
            val value = peak / 255f
            if (value > out[b]) out[b] = value
        }
        return out
    }

    /**
     * The [SpeakerLabels] value per bucket: the speaker heard most in it, else plain speech, else
     * background, else [SpeakerLabels.NONE] (not analysed).
     */
    fun labels(fromMs: Long, toMs: Long, buckets: Int): ByteArray {
        val out = ByteArray(buckets.coerceAtLeast(0))
        val counts = IntArray(SpeakerLabels.FIRST_SPEAKER + SpeakerLabels.MAX_COLORS)
        forEachBucket(fromMs, toMs, buckets) { seg, b, i0, i1 ->
            val speakers = seg.speakers ?: return@forEachBucket
            counts.fill(0)
            for (i in i0 until minOf(i1, speakers.size)) {
                val label = speakers[i].toInt() and 0xFF
                if (label < counts.size) counts[label]++
            }
            var best = -1
            for (label in SpeakerLabels.FIRST_SPEAKER until counts.size) {
                if (counts[label] > 0 && (best < 0 || counts[label] > counts[best])) best = label
            }
            val label = when {
                best >= 0 -> best
                counts[SpeakerLabels.SPEECH.toInt()] > 0 -> SpeakerLabels.SPEECH.toInt()
                counts[SpeakerLabels.BACKGROUND.toInt()] > 0 -> SpeakerLabels.BACKGROUND.toInt()
                else -> 0
            }
            // Where two segments share a bucket, the more specific label wins.
            if (label > (out[b].toInt() and 0xFF)) out[b] = label.toByte()
        }
        return out
    }

    /** Calls [action] with the frame range [i0, i1) of each segment that falls in each bucket. */
    private inline fun forEachBucket(
        fromMs: Long,
        toMs: Long,
        buckets: Int,
        action: (seg: SegmentLevels, bucket: Int, i0: Int, i1: Int) -> Unit,
    ) {
        if (buckets <= 0 || toMs <= fromMs) return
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
                action(seg, b, i0, i1)
            }
        }
    }

    companion object {
        val EMPTY = Timeline(emptyList())

        fun load(segments: List<Segment>): Timeline = Timeline(
            segments.mapNotNull { segment ->
                val levels = runCatching { segment.levelFile.readBytes() }.getOrNull()
                if (levels == null || levels.isEmpty()) {
                    null
                } else {
                    val speakers = segment.speakerFile.takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }
                    SegmentLevels(segment.startMs, segment.frameMs, levels, speakers)
                }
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
