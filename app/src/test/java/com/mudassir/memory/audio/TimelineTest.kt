package com.mudassir.memory.audio

import com.mudassir.memory.ml.SpeakerLabels
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TimelineTest {
    private lateinit var dir: File
    private val frameMs = AudioConfig.frameDurationMs(AudioConfig.SAMPLE_RATE)

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("memory-timeline-test").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun levels(startMs: Long, frames: Int) = SegmentLevels(startMs, frameMs, ByteArray(frames) { 50 })

    @Test
    fun gapsAreWhereNothingWasRecorded() {
        val frames10s = (10_000 / frameMs).toInt()
        val tl = Timeline(
            listOf(
                levels(0, frames10s), // 0-10 s
                levels(10_050, frames10s), // a block boundary: 50 ms is not a gap
                levels(60_000, frames10s), // stopped for ~40 s
            ),
        )
        val gaps = tl.gaps(0, tl.endMs)
        assertEquals(1, gaps.size)
        assertTrue(gaps[0].first in 20_000L..20_100L)
        assertEquals(60_000L, gaps[0].last)
        // Clipped to the view, and none when the view misses it.
        assertEquals(30_000L..60_000L, tl.gaps(30_000, 65_000).single())
        assertTrue(tl.gaps(0, 15_000).isEmpty())
    }

    @Test
    fun loaderOnlyRereadsFilesThatChanged() {
        val store = SegmentStore(dir)
        fun write(startMs: Long, frames: Int) {
            val (audio, lvl) = store.filesFor(startMs, AudioConfig.SAMPLE_RATE)
            audio.writeBytes(ByteArray(frames))
            lvl.writeBytes(ByteArray(frames) { 9 })
        }
        write(1_000, 100)
        write(100_000, 50) // the segment being recorded
        val loader = TimelineLoader()
        val first = loader.load(store.list())
        assertEquals(2, loader.lastReads)

        val (_, growing) = store.filesFor(100_000, AudioConfig.SAMPLE_RATE)
        growing.appendBytes(ByteArray(10) { 9 })
        val second = loader.load(store.list())
        assertEquals(1, loader.lastReads) // only the growing one
        assertSame(first.segments[0], second.segments[0])
        assertEquals(60, second.segments[1].levels.size)

        // Speaker labels written later are picked up too.
        store.speakerFileFor(1_000, AudioConfig.SAMPLE_RATE).writeBytes(ByteArray(100) { SpeakerLabels.speaker(0) })
        val third = loader.load(store.list())
        assertEquals(1, loader.lastReads)
        assertEquals(SpeakerLabels.speaker(0), third.segments[0].speakers!![0])

        // A segment moved to the trash keeps its cached levels.
        store.cleanup(nowMs = 100_000 + 4 * 3_600_000L, blockMs = 30 * 60_000L)
        loader.load(store.listAll())
        assertEquals(0, loader.lastReads)
    }
}
