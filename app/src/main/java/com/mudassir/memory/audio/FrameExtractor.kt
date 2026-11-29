package com.mudassir.memory.audio

import java.io.IOException
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong

/** Pulls the AAC frames covering a wall-clock time range out of the buffer and trash. */
object FrameExtractor {
    class Result(val frames: Int, val sampleRate: Int, val firstFrameMs: Long) {
        val durationMs: Long
            get() = if (sampleRate == 0) 0 else (frames * AudioConfig.frameDurationMs(sampleRate)).roundToLong()
    }

    /**
     * Calls [sink] with each ADTS frame (header included) in [fromMs, toMs), in time order across
     * segments. Gaps where nothing was recorded are skipped. Only segments with [sampleRate] (or the
     * first segment's rate) are used.
     */
    fun extract(
        segments: List<Segment>,
        fromMs: Long,
        toMs: Long,
        sampleRate: Int = 0,
        sink: (frame: ByteArray, length: Int, headerSize: Int) -> Unit,
    ): Result {
        val buffer = ByteArray(Adts.MAX_FRAME_SIZE + 1)
        var rate = sampleRate
        var frames = 0
        var firstFrameMs = -1L
        for (segment in segments.sortedBy { it.startMs }) {
            if (segment.startMs >= toMs || segment.endMs <= fromMs) continue
            if (rate != 0 && segment.sampleRate != rate) continue
            val first = floor((fromMs - segment.startMs) / segment.frameMs).toInt().coerceAtLeast(0)
            val end = ceil((toMs - segment.startMs) / segment.frameMs).toInt()
            try {
                AdtsReader(segment.audioFile).use { reader ->
                    var index = 0
                    while (index < end) {
                        val length = reader.next(buffer)
                        if (length < 0) break
                        if (index >= first) {
                            if (firstFrameMs < 0) firstFrameMs = segment.timeOfFrame(index)
                            rate = segment.sampleRate
                            sink(buffer, length, reader.headerSize)
                            frames++
                        }
                        index++
                    }
                }
            } catch (_: IOException) {
                // Segment deleted or unreadable: skip it.
            }
        }
        return Result(frames, rate, firstFrameMs)
    }
}
