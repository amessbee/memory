package com.mudassir.memory.audio

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToLong

/**
 * One continuous run of recorded audio: `seg_<startMs>_<sampleRate>.aac` (ADTS frames) plus a
 * `.lvl` file with one loudness byte per frame. A segment never crosses a block boundary.
 */
data class Segment(
    val audioFile: File,
    val levelFile: File,
    val startMs: Long,
    val sampleRate: Int,
    val frameCount: Int,
) {
    val frameMs: Double get() = AudioConfig.frameDurationMs(sampleRate)
    val endMs: Long get() = startMs + (frameCount * frameMs).roundToLong()
    fun timeOfFrame(index: Int): Long = startMs + (index * frameMs).roundToLong()
}

/** While held (app on screen, export running), old blocks are not deleted. */
object RetentionHold {
    private val count = AtomicInteger(0)
    val isHeld: Boolean get() = count.get() > 0
    fun acquire() {
        count.incrementAndGet()
    }

    fun release() {
        count.updateAndGet { if (it > 0) it - 1 else 0 }
    }

    inline fun <T> hold(block: () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }
}

class SegmentStore(val dir: File) {
    init {
        dir.mkdirs()
    }

    fun filesFor(startMs: Long, sampleRate: Int): Pair<File, File> {
        val base = "seg_${startMs}_$sampleRate"
        return File(dir, "$base.aac") to File(dir, "$base.lvl")
    }

    fun list(): List<Segment> {
        val files = dir.listFiles() ?: return emptyList()
        return files.mapNotNull { file ->
            val match = NAME.matchEntire(file.name) ?: return@mapNotNull null
            val start = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            val sampleRate = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val levels = File(dir, file.name.removeSuffix(".aac") + ".lvl")
            Segment(file, levels, start, sampleRate, levels.length().toInt())
        }.sortedBy { it.startMs }
    }

    /**
     * Keeps the block containing [nowMs] and the one before it; deletes everything older.
     * Returns the number of segments deleted.
     */
    fun cleanup(nowMs: Long, blockMs: Long): Int {
        if (RetentionHold.isHeld) return 0
        val oldestKept = Blocks.index(nowMs, blockMs) - 1
        var deleted = 0
        for (segment in list()) {
            if (Blocks.index(segment.startMs, blockMs) < oldestKept) {
                segment.audioFile.delete()
                segment.levelFile.delete()
                deleted++
            }
        }
        // Level files whose audio is gone (e.g. interrupted delete).
        dir.listFiles { f -> f.name.endsWith(".lvl") }?.forEach { lvl ->
            if (!File(dir, lvl.name.removeSuffix(".lvl") + ".aac").exists()) lvl.delete()
        }
        return deleted
    }

    fun totalBytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    private companion object {
        val NAME = Regex("""seg_(\d+)_(\d+)\.aac""")
    }
}
