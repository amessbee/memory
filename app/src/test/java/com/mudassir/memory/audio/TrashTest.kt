package com.mudassir.memory.audio

import com.mudassir.memory.data.TrashPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TrashTest {
    private lateinit var dir: File
    private val block = 30 * 60_000L
    private val sampleRate = AudioConfig.SAMPLE_RATE

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("memory-trash-test").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
        while (RetentionHold.isHeld) RetentionHold.release()
    }

    /** A fake segment of [frames] frames, 100 bytes of audio each. */
    private fun segment(store: SegmentStore, startMs: Long, frames: Int = 10) {
        val (audio, levels) = store.filesFor(startMs, sampleRate)
        audio.writeBytes(ByteArray(frames * 100))
        levels.writeBytes(ByteArray(frames))
    }

    /** Segments in three old blocks plus the current one, then cleanup at [now]. */
    private fun storeWithTrash(): Pair<SegmentStore, Long> {
        val store = SegmentStore(dir)
        val now = Blocks.start(1_000_000, block) + 60_000
        val current = Blocks.startOf(now, block)
        segment(store, current - 4 * block + 1_000)
        segment(store, current - 3 * block + 1_000)
        segment(store, current - 3 * block + 600_000) // two segments in one block (e.g. a restart)
        segment(store, current - 2 * block + 1_000)
        segment(store, current + 1_000)
        store.cleanup(now, block)
        return store to current
    }

    @Test
    fun trashedSegmentsGroupIntoBlocks() {
        val (store, current) = storeWithTrash()
        val blocks = TrashBlock.group(store.listTrash(), block)
        assertEquals(3, blocks.size)
        assertEquals(listOf(current - 4 * block, current - 3 * block, current - 2 * block).map { it + 1_000 }, blocks.map { it.startMs })
        assertEquals(2 * 1_010L, blocks[1].bytes) // both segments of that block, audio + levels
    }

    @Test
    fun openingTheAppTidiesUpUnlessAnExportIsRunning() {
        val store = SegmentStore(dir)
        val now = Blocks.start(1_000_000, block) + 60_000
        segment(store, Blocks.startOf(now, block) - 3 * block + 1_000)
        RetentionHold.acquire() // the app on screen
        assertEquals(0, store.cleanup(now, block)) // the recorder leaves it while it's on screen
        RetentionHold.acquire() // an export reading the files
        assertEquals(0, store.cleanup(now, block, ownHolds = 1))
        RetentionHold.release()
        assertEquals(1, store.cleanup(now, block, ownHolds = 1)) // opening the app
    }

    @Test
    fun deletingOneBlockKeepsTheOthers() {
        val (store, current) = storeWithTrash()
        val freed = store.deleteTrashBlock(current - 3 * block + 1_000, block)
        assertEquals(2 * 1_010L, freed) // both segments of that block
        val left = TrashBlock.group(store.listTrash(), block).map { it.startMs }
        assertEquals(listOf(current - 4 * block, current - 2 * block).map { it + 1_000 }, left)
        assertEquals(1, store.list().size) // the live buffer is untouched
        assertTrue(store.trashDir.listFiles()!!.none { it.name.startsWith("seg_${current - 3 * block}") })
    }

    @Test
    fun emptyTrashDeletesOnlyTheTrash() {
        val (store, _) = storeWithTrash()
        val freed = store.emptyTrash()
        assertEquals(4 * 1_010L, freed)
        assertTrue(store.listTrash().isEmpty())
        assertEquals(0L, store.trashBytes())
        assertEquals(1, store.list().size) // current block untouched
    }

    @Test
    fun deletingForSpaceStartsWithTheOldest() {
        val (store, current) = storeWithTrash()
        store.deleteOldestTrash(1_500) // more than one segment's worth
        assertEquals(
            listOf(current - 3 * block + 600_000, current - 2 * block + 1_000),
            store.listTrash().map { it.startMs },
        )
    }

    @Test
    fun strayLevelFileFollowsItsAudioIntoTheTrash() {
        val store = SegmentStore(dir)
        segment(store, 5_000L)
        val (audio, levels) = store.filesFor(5_000L, sampleRate)
        audio.renameTo(File(store.trashDir, audio.name)) // move interrupted halfway
        store.cleanup(5_000L, block)
        assertFalse(levels.exists())
        assertEquals(10, store.listTrash().single().frameCount)
    }

    @Test
    fun reminderRules() {
        val gb = 1L shl 30
        val limit = gb
        assertFalse(TrashPolicy.needsAttention(trashBytes = 500L shl 20, freeBytes = 20 * gb, limitBytes = limit))
        assertTrue(TrashPolicy.needsAttention(trashBytes = gb, freeBytes = 20 * gb, limitBytes = limit))
        // Low phone storage: remind about a smaller trash, but not a trivial one.
        assertTrue(TrashPolicy.needsAttention(trashBytes = 200L shl 20, freeBytes = gb + gb / 2, limitBytes = limit))
        assertFalse(TrashPolicy.needsAttention(trashBytes = 10L shl 20, freeBytes = gb + gb / 2, limitBytes = limit))

        assertEquals(0L, TrashPolicy.bytesToFree(freeBytes = 5 * gb))
        assertEquals(TrashPolicy.TARGET_FREE_BYTES - gb / 2, TrashPolicy.bytesToFree(freeBytes = gb / 2))

        val day = TrashPolicy.REMIND_EVERY_MS
        assertTrue(TrashPolicy.shouldRemind(nowMs = 10 * day, lastReminderMs = 0L))
        assertFalse(TrashPolicy.shouldRemind(nowMs = 10 * day, lastReminderMs = 10 * day - 60_000))
    }
}
