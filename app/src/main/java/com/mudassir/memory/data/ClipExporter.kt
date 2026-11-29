package com.mudassir.memory.data

import android.content.Context
import com.mudassir.memory.audio.AudioConfig
import com.mudassir.memory.audio.FrameExtractor
import com.mudassir.memory.audio.M4aWriter
import com.mudassir.memory.audio.RetentionHold
import com.mudassir.memory.audio.SavedRanges
import com.mudassir.memory.audio.SegmentStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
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
        M4aWriter(out, sampleRate, AudioConfig.CHANNELS).use { writer ->
            val result = FrameExtractor.extract(segments, fromMs, toMs, sampleRate) { frame, length, headerSize ->
                writer.write(frame, length, headerSize)
            }
            if (result.frames == 0) throw NothingRecordedException()
            result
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
