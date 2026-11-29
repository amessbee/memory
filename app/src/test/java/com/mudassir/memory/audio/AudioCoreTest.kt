package com.mudassir.memory.audio

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.TimeZone
import kotlin.math.roundToLong

class AudioCoreTest {
    private lateinit var dir: File
    private val sampleRate = AudioConfig.SAMPLE_RATE
    private val frameMs = AudioConfig.frameDurationMs(sampleRate)

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("memory-test").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
        while (RetentionHold.isHeld) RetentionHold.release()
    }

    /** Writes a segment whose frame i has payload bytes all equal to (tag + i) and level i % 256. */
    private fun writeSegment(store: SegmentStore, startMs: Long, frames: Int, tag: Int = 0) {
        val (audio, levels) = store.filesFor(startMs, sampleRate)
        val header = ByteArray(Adts.HEADER_SIZE)
        audio.outputStream().use { out ->
            for (i in 0 until frames) {
                val payload = ByteArray(10 + i % 50) { (tag + i).toByte() }
                Adts.writeHeader(header, payload.size, sampleRate, 1)
                out.write(header)
                out.write(payload)
            }
        }
        levels.writeBytes(ByteArray(frames) { (it % 256).toByte() })
    }

    @Test
    fun adtsHeaderRoundTrips() {
        val header = ByteArray(Adts.HEADER_SIZE)
        for (payload in listOf(1, 300, 1234, Adts.MAX_FRAME_SIZE - Adts.HEADER_SIZE)) {
            Adts.writeHeader(header, payload, 44_100, 1)
            assertEquals(payload + Adts.HEADER_SIZE, Adts.frameLength(header))
            assertEquals(7, Adts.headerSize(header))
        }
    }

    @Test
    fun audioSpecificConfigForAacLc44kMono() {
        assertArrayEquals(byteArrayOf(0x12, 0x08), Adts.audioSpecificConfig(44_100, 1))
    }

    @Test
    fun readerStopsAtPartialFrame() {
        val store = SegmentStore(dir)
        writeSegment(store, 1_000L, 5)
        val audio = store.list().single().audioFile
        audio.appendBytes(byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50)) // half-written header
        val buf = ByteArray(Adts.MAX_FRAME_SIZE + 1)
        var count = 0
        AdtsReader(audio).use { while (it.next(buf) > 0) count++ }
        assertEquals(5, count)
    }

    @Test
    fun blocksAlignToLocalClock() {
        val pkt = TimeZone.getTimeZone("Asia/Karachi") // UTC+5
        val block = 30 * 60_000L
        // 2026-11-27 07:10 PKT = 02:10 UTC
        val t = 1_795_745_400_000L // 2026-11-27T02:10:00Z
        val start = Blocks.startOf(t, block, pkt)
        assertEquals(1_795_744_800_000L, start) // 02:00Z = 07:00 PKT
        assertEquals(Blocks.index(t, block, pkt), Blocks.index(start, block, pkt))
        assertEquals(Blocks.index(t, block, pkt) + 1, Blocks.index(start + block, block, pkt))

        val nepal = TimeZone.getTimeZone("Asia/Kathmandu") // UTC+5:45
        val s2 = Blocks.startOf(t, block, nepal)
        assertEquals(0L, (s2 + nepal.rawOffset) % block)
    }

    @Test
    fun cleanupKeepsCurrentAndPreviousBlockAndTrashesOlder() {
        val store = SegmentStore(dir)
        val block = 30 * 60_000L
        val base = Blocks.start(1_000_000, block) // some block start
        writeSegment(store, base - 2 * block + 5_000, 3) // two blocks ago -> trash
        writeSegment(store, base - block + 5_000, 3) // previous block -> kept
        writeSegment(store, base + 1_000, 3) // current block -> kept
        val moved = store.cleanup(base + 10 * 60_000L, block)
        assertEquals(1, moved)
        assertEquals(listOf(base - block + 5_000, base + 1_000), store.list().map { it.startMs })
        val trashed = store.listTrash().single()
        assertEquals(base - 2 * block + 5_000, trashed.startMs)
        assertEquals(3, trashed.frameCount) // level file moved along with the audio
        assertEquals(3, store.listAll().size)
    }

    @Test
    fun cleanupWaitsWhileHeld() {
        val store = SegmentStore(dir)
        val block = 30 * 60_000L
        writeSegment(store, 0L, 3)
        RetentionHold.acquire()
        assertEquals(0, store.cleanup(10 * block, block))
        RetentionHold.release()
        assertEquals(1, store.cleanup(10 * block, block))
        assertTrue(store.list().isEmpty())
        assertFalse(dir.listFiles()!!.any { it.name.endsWith(".lvl") })
        assertEquals(1, store.listTrash().size)
    }

    @Test
    fun extractsFramesAcrossSegments() {
        val store = SegmentStore(dir)
        val a = 1_000_000L
        val framesA = 100
        writeSegment(store, a, framesA, tag = 0)
        val b = a + (framesA * frameMs).roundToLong() // seamless continuation
        writeSegment(store, b, 100, tag = 100)

        // From frame 90 of A to frame 10 of B.
        val from = a + (90 * frameMs).roundToLong()
        val to = b + (10 * frameMs).roundToLong()
        val tags = mutableListOf<Int>()
        val result = FrameExtractor.extract(store.list(), from, to) { frame, _, headerSize ->
            tags += frame[headerSize].toInt() and 0xFF
        }
        assertEquals((90 until 100).toList() + (100 until 110).toList(), tags)
        assertEquals(20, result.frames)
        assertEquals(sampleRate, result.sampleRate)
        assertTrue(kotlin.math.abs(result.firstFrameMs - from) <= 1)
    }

    @Test
    fun extractOutsideBufferIsEmpty() {
        val store = SegmentStore(dir)
        writeSegment(store, 1_000_000L, 50)
        val result = FrameExtractor.extract(store.list(), 0L, 500_000L) { _, _, _ -> }
        assertEquals(0, result.frames)
    }

    @Test
    fun timelinePeaksCoverRecordedSpanOnly() {
        val store = SegmentStore(dir)
        writeSegment(store, 10_000L, 431) // ~10 s
        val tl = Timeline.load(store.list())
        assertEquals(10_000L, tl.startMs)
        assertTrue(tl.endMs in 19_990L..20_010L)
        val peaks = tl.peaks(0L, 30_000L, 30)
        assertTrue(peaks.take(10).all { it < 0f }) // before recording
        assertTrue(peaks.slice(10 until 19).all { it >= 0f })
        assertTrue(peaks.takeLast(9).all { it < 0f }) // after recording
    }

    @Test
    fun levelsScale() {
        assertEquals(0, Levels.fromPeak(0))
        assertEquals(255, Levels.fromPeak(32767))
        assertTrue(Levels.fromPeak(1000) in 1..254)
    }
}
