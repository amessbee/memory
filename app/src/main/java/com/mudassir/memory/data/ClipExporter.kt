package com.mudassir.memory.data

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import com.mudassir.memory.audio.Adts
import com.mudassir.memory.audio.AudioConfig
import com.mudassir.memory.audio.FrameExtractor
import com.mudassir.memory.audio.RetentionHold
import com.mudassir.memory.audio.SavedRanges
import com.mudassir.memory.audio.SegmentStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class NothingRecordedException : Exception("Nothing was recorded in that time range")

/** Cuts time ranges out of the buffer or trash without re-encoding (frame-accurate, ~23 ms). */
class ClipExporter(private val context: Context, private val store: SegmentStore) {

    /** Raw ADTS copy, used for quick preview playback. */
    fun writeAdts(fromMs: Long, toMs: Long, out: File): FrameExtractor.Result = RetentionHold.hold {
        out.outputStream().buffered().use { stream ->
            FrameExtractor.extract(store.listAll(), fromMs, toMs) { frame, length, _ ->
                stream.write(frame, 0, length)
            }
        }
    }

    /** Wraps the frames in an MP4 container (.m4a), which every phone, chat app and computer plays. */
    fun writeM4a(fromMs: Long, toMs: Long, out: File): FrameExtractor.Result = RetentionHold.hold {
        val segments = store.listAll()
        val sampleRate = segments.firstOrNull { it.endMs > fromMs && it.startMs < toMs }?.sampleRate
            ?: throw NothingRecordedException()
        val channels = AudioConfig.CHANNELS
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(Adts.audioSpecificConfig(sampleRate, channels)))
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AudioConfig.BIT_RATE)
        }
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        try {
            val track = muxer.addTrack(format)
            muxer.start()
            started = true
            val sample = ByteBuffer.allocateDirect(Adts.MAX_FRAME_SIZE)
            val info = MediaCodec.BufferInfo()
            var index = 0L
            val result = FrameExtractor.extract(segments, fromMs, toMs, sampleRate) { frame, length, headerSize ->
                sample.clear()
                sample.put(frame, headerSize, length - headerSize)
                sample.flip()
                val ptsUs = index * AudioConfig.SAMPLES_PER_FRAME * 1_000_000L / sampleRate
                info.set(0, length - headerSize, ptsUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                muxer.writeSampleData(track, sample, info)
                index++
            }
            if (result.frames == 0) throw NothingRecordedException()
            result
        } finally {
            if (started) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    /** Saves [fromMs, toMs) permanently to the phone's Recordings/Memory folder. */
    suspend fun saveToLibrary(fromMs: Long, toMs: Long, title: String): SavedClip = withContext(Dispatchers.IO) {
        val tmp = File(context.cacheDir, "export-${System.nanoTime()}.m4a")
        try {
            val result = writeM4a(fromMs, toMs, tmp)
            val clip = SavedClips.insert(context, tmp, title, result.durationMs)
            SavedRanges.add(result.firstFrameMs, result.firstFrameMs + result.durationMs)
            clip
        } finally {
            tmp.delete()
        }
    }
}

object ClipNames {
    fun default(timeMs: Long): String =
        "Moment " + SimpleDateFormat("d MMM yyyy, HH.mm.ss", Locale.getDefault()).format(Date(timeMs))
}
