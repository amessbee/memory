package com.mudassir.memory.audio

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToLong

/**
 * One continuous run of recorded audio: `seg_<startMs>_<sampleRate>.aac` (ADTS frames) plus a
 * `.lvl` file with one loudness byte per frame and, when speaker colours are on, a `.spk` file with
 * one [SpeakerLabels] byte per frame. A segment never crosses a block boundary.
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
    val speakerFile: File get() = File(audioFile.parentFile, audioFile.name.removeSuffix(".aac") + ".spk")
    val bytes: Long get() = audioFile.length() + levelFile.length() + speakerFile.length()
    fun timeOfFrame(index: Int): Long = startMs + (index * frameMs).roundToLong()
}

/** While held (app on screen, export running), old blocks are not moved to the trash. */
object RetentionHold {
    private val count = AtomicInteger(0)
    val isHeld: Boolean get() = count.get() > 0
    val holders: Int get() = count.get()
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

/**
 * The rolling buffer in [dir] (the block being recorded and the one before it) and, in [trashDir],
 * every older block. Nothing in the trash is deleted until the user empties it, or the phone is
 * nearly full (see [deleteOldestTrash]).
 */
class SegmentStore(val dir: File) {
    val trashDir = File(dir, "trash")

    init {
        dir.mkdirs()
        trashDir.mkdirs()
    }

    fun filesFor(startMs: Long, sampleRate: Int): Pair<File, File> {
        val base = "seg_${startMs}_$sampleRate"
        return File(dir, "$base.aac") to File(dir, "$base.lvl")
    }

    fun speakerFileFor(startMs: Long, sampleRate: Int): File = File(dir, "seg_${startMs}_$sampleRate.spk")

    /** Segments in the rolling buffer, oldest first. */
    fun list(): List<Segment> = listIn(dir)

    /** Segments in the trash, oldest first. */
    fun listTrash(): List<Segment> = listIn(trashDir)

    /** Everything that can still be played or clipped, oldest first. */
    fun listAll(): List<Segment> = (list() + listTrash()).sortedBy { it.startMs }

    private fun listIn(folder: File): List<Segment> {
        val files = folder.listFiles() ?: return emptyList()
        return files.mapNotNull { file ->
            val match = NAME.matchEntire(file.name) ?: return@mapNotNull null
            val start = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            val sampleRate = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val levels = File(folder, file.name.removeSuffix(".aac") + ".lvl")
            Segment(file, levels, start, sampleRate, levels.length().toInt())
        }.sortedBy { it.startMs }
    }

    /**
     * Keeps the block containing [nowMs] and the one before it in the buffer and moves everything
     * older to the trash. Returns the number of segments moved. Does nothing while [RetentionHold]
     * is held, except for [ownHolds] the caller itself has taken.
     */
    fun cleanup(nowMs: Long, blockMs: Long, ownHolds: Int = 0): Int {
        if (RetentionHold.holders > ownHolds) return 0
        val oldestKept = Blocks.index(nowMs, blockMs) - 1
        var moved = 0
        for (segment in list()) {
            if (Blocks.index(segment.startMs, blockMs) < oldestKept) {
                moveToTrash(segment.audioFile)
                moveToTrash(segment.levelFile)
                moveToTrash(segment.speakerFile)
                moved++
            }
        }
        // Side files left behind by an interrupted move (audio already in the trash) or delete.
        dir.listFiles { f -> f.isFile && (f.name.endsWith(".lvl") || f.name.endsWith(".spk")) }?.forEach { side ->
            val base = side.name.substringBeforeLast('.')
            when {
                File(dir, "$base.aac").exists() -> Unit
                File(trashDir, "$base.aac").exists() && !File(trashDir, side.name).exists() -> moveToTrash(side)
                else -> side.delete()
            }
        }
        return moved
    }

    private fun moveToTrash(file: File) {
        if (!file.exists()) return
        trashDir.mkdirs()
        // Same folder tree, so this is a rename: instant, and an open reader keeps working.
        file.renameTo(File(trashDir, file.name))
    }

    /** Permanently deletes everything in the trash. Returns the bytes freed. */
    fun emptyTrash(): Long {
        var freed = 0L
        trashDir.listFiles()?.forEach { file ->
            val length = file.length()
            if (file.delete()) freed += length
        }
        return freed
    }

    /** Permanently deletes the trashed block that starts at [blockStartMs]. Returns the bytes freed. */
    fun deleteTrashBlock(blockStartMs: Long, blockMs: Long): Long {
        val index = Blocks.index(blockStartMs, blockMs)
        var freed = 0L
        for (segment in listTrash()) {
            if (Blocks.index(segment.startMs, blockMs) != index) continue
            val length = segment.bytes
            segment.audioFile.delete()
            segment.levelFile.delete()
            segment.speakerFile.delete()
            freed += length
        }
        trashDir.setLastModified(System.currentTimeMillis()) // the Record tab reloads when this changes
        return freed
    }

    /** Deletes trash oldest-first until about [bytes] are freed. Returns the bytes actually freed. */
    fun deleteOldestTrash(bytes: Long): Long {
        var freed = 0L
        for (segment in listTrash()) {
            if (freed >= bytes) break
            val length = segment.bytes
            segment.audioFile.delete()
            segment.levelFile.delete()
            segment.speakerFile.delete()
            freed += length
        }
        return freed
    }

    fun bufferBytes(): Long = dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    fun trashBytes(): Long = trashDir.listFiles()?.sumOf { it.length() } ?: 0L

    /** Free space on the phone's internal storage, as available to this app. */
    fun freeBytes(): Long = dir.usableSpace

    private companion object {
        val NAME = Regex("""seg_(\d+)_(\d+)\.aac""")
    }
}

/** One clock-aligned block's worth of audio in the trash. */
data class TrashBlock(val startMs: Long, val endMs: Long, val audioMs: Long, val bytes: Long) {
    companion object {
        /** Groups segments by the block they started in, oldest first. */
        fun group(segments: List<Segment>, blockMs: Long): List<TrashBlock> =
            segments.groupBy { Blocks.index(it.startMs, blockMs) }.toSortedMap().values.map { group ->
                TrashBlock(
                    startMs = group.minOf { it.startMs },
                    endMs = group.maxOf { it.endMs },
                    audioMs = group.sumOf { it.endMs - it.startMs },
                    bytes = group.sumOf { it.bytes },
                )
            }
    }
}
