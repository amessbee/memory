package com.mudassir.memory.audio

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream

class SegmentWriter private constructor(
    val startMs: Long,
    audio: File,
    levels: File,
    /** Written separately by the speaker tagger; frame i lines up with level i. */
    val speakerFile: File,
) : Closeable {
    private val audioOut = BufferedOutputStream(FileOutputStream(audio, true), 32 * 1024)
    private val levelOut = BufferedOutputStream(FileOutputStream(levels, true), 4 * 1024)

    fun writeFrame(frame: ByteArray, length: Int) = audioOut.write(frame, 0, length)

    fun writeLevel(level: Int) = levelOut.write(level)

    fun flush() {
        audioOut.flush()
        levelOut.flush()
    }

    override fun close() {
        runCatching { flush() }
        runCatching { audioOut.close() }
        runCatching { levelOut.close() }
    }

    companion object {
        fun open(store: SegmentStore, startMs: Long, sampleRate: Int): SegmentWriter {
            val (audio, levels) = store.filesFor(startMs, sampleRate)
            return SegmentWriter(startMs, audio, levels, store.speakerFileFor(startMs, sampleRate))
        }
    }
}
