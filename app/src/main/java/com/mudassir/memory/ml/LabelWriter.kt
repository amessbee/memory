package com.mudassir.memory.ml

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * Writes speaker labels by global frame number into the right segment's `.spk` file. Labels arrive
 * a few seconds after the audio (when a stretch of speech ends), possibly after the recorder has
 * moved on to the next segment, so recent segments are remembered.
 */
class LabelWriter : Closeable {
    private class Target(val firstFrame: Long, val file: File) {
        var raf: RandomAccessFile? = null
    }

    private val targets = ArrayList<Target>()

    fun onSegment(file: File, firstFrame: Long) {
        targets.filter { it.file == file }.forEach { old -> old.raf?.let { runCatching { it.close() } } }
        targets.removeAll { it.file == file }
        targets += Target(firstFrame, file)
        targets.sortBy { it.firstFrame }
        while (targets.size > KEEP) targets.removeAt(0).raf?.let { runCatching { it.close() } }
    }

    /** Sets frames [fromFrame, toFrame) to [label]. */
    fun write(fromFrame: Long, toFrame: Long, label: Byte) {
        if (toFrame <= fromFrame) return
        for (i in targets.indices) {
            val t = targets[i]
            val end = if (i + 1 < targets.size) targets[i + 1].firstFrame else Long.MAX_VALUE
            val a = maxOf(fromFrame, t.firstFrame)
            val b = minOf(toFrame, end)
            if (a >= b) continue
            val raf = open(t) ?: continue
            raf.seek(a - t.firstFrame)
            raf.write(ByteArray((b - a).toInt()) { label })
        }
    }

    private fun open(t: Target): RandomAccessFile? {
        t.raf?.let { return it }
        // Only label audio that still exists here: never create a stray file next to moved or deleted audio.
        val audio = File(t.file.parentFile, t.file.name.removeSuffix(".spk") + ".aac")
        if (!audio.exists()) return null
        return runCatching { RandomAccessFile(t.file, "rw") }.getOrNull()?.also { t.raf = it }
    }

    override fun close() {
        targets.forEach { t -> t.raf?.let { runCatching { it.close() } } }
        targets.clear()
    }

    private companion object {
        const val KEEP = 4
    }
}
