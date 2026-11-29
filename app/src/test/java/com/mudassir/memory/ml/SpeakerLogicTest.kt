package com.mudassir.memory.ml

import com.mudassir.memory.audio.SegmentLevels
import com.mudassir.memory.audio.Timeline
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class SpeakerLogicTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("memory-ml-test").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun rms(x: FloatArray, from: Int = 0) = sqrt(x.drop(from).map { it * it }.average()).toFloat()

    private fun tone(freq: Double, rate: Int, seconds: Double) =
        FloatArray((rate * seconds).toInt()) { (0.5 * sin(2 * PI * freq * it / rate)).toFloat() }

    @Test
    fun resamplerKeepsVoiceBandAndRemovesHighFrequencies() {
        // Fed in uneven chunks, like the recorder does.
        fun run(input: FloatArray): FloatArray {
            val r = Resampler(44_100, 16_000)
            val out = ArrayList<Float>()
            var i = 0
            var chunk = 1000
            while (i < input.size) {
                val n = minOf(chunk, input.size - i)
                out += r.process(input.copyOfRange(i, i + n)).toList()
                i += n
                chunk = if (chunk == 1000) 2048 else 1000
            }
            return out.toFloatArray()
        }
        val voice = run(tone(1_000.0, 44_100, 1.0))
        assertTrue("about 16k samples per second, got ${voice.size}", abs(voice.size - 16_000) < 40)
        assertEquals(0.5f / sqrt(2f), rms(voice, from = 100), 0.01f) // 1 kHz passes at full level
        val high = run(tone(12_000.0, 44_100, 1.0))
        assertTrue("12 kHz must not fold into the voice band", rms(high, from = 100) < 0.01f)
    }

    private fun unit(vararg v: Float): FloatArray {
        val n = sqrt(v.map { it * it }.sum())
        return FloatArray(v.size) { v[it] / n }
    }

    @Test
    fun clustererGroupsSimilarVoiceprints() {
        val c = SpeakerClusterer()
        val a = c.assign(unit(1f, 0f, 0f), 0.4f, 1)
        val a2 = c.assign(unit(0.9f, 0.2f, 0f), 0.4f, 2) // close to a
        val b = c.assign(unit(0f, 1f, 0f), 0.4f, 3) // orthogonal: someone else
        val b2 = c.assign(unit(0.1f, 0.95f, 0.1f), 0.4f, 4)
        assertEquals(a, a2)
        assertEquals(b, b2)
        assertNotEquals(a, b)
        assertEquals(2, c.count)
        // A stricter threshold splits voices that a looser one would merge.
        val strict = SpeakerClusterer()
        val x = strict.assign(unit(1f, 0f, 0f), 0.95f, 1)
        assertNotEquals(x, strict.assign(unit(0.9f, 0.3f, 0f), 0.95f, 2))
    }

    @Test
    fun clustererSurvivesSaveAndLoad() {
        val c = SpeakerClusterer()
        val a = c.assign(unit(1f, 0f, 0f), 0.4f, 1)
        val bytes = ByteArrayOutputStream().also { c.save(DataOutputStream(it)) }.toByteArray()
        val loaded = SpeakerClusterer().apply { load(DataInputStream(ByteArrayInputStream(bytes))) }
        assertEquals(a, loaded.assign(unit(0.95f, 0.1f, 0f), 0.4f, 2))
        assertNotEquals(a, loaded.assign(unit(0f, 0f, 1f), 0.4f, 3)) // new ids continue after old ones
    }

    @Test
    fun coloursAreReusedLeastRecentlyUsedFirst() {
        val slots = ColorSlots()
        assertEquals(0, slots.slotFor(speakerId = 10, maxColors = 3, nowMs = 1))
        assertEquals(1, slots.slotFor(11, 3, 2))
        assertEquals(2, slots.slotFor(12, 3, 3))
        assertEquals(0, slots.slotFor(10, 3, 4)) // speaker 10 is heard again: keeps its colour
        // All 3 colours taken: newcomer gets the one unused the longest (11's, last used at t=2).
        assertEquals(1, slots.slotFor(13, 3, 5))
        // Never more colours than allowed, even with many voices.
        val many = (20 until 40).map { slots.slotFor(it, 3, 10L + it) }
        assertTrue(many.all { it in 0..2 })
        // Lowering the limit moves a speaker off a colour beyond it.
        val s = ColorSlots()
        repeat(5) { s.slotFor(it, 12, it.toLong()) }
        assertTrue(s.slotFor(4, 2, 100) in 0..1)
    }

    @Test
    fun labelWriterPutsFramesInTheRightSegmentFile() {
        val a = File(dir, "seg_1_44100.spk")
        val b = File(dir, "seg_2_44100.spk")
        File(dir, "seg_1_44100.aac").writeText("x")
        File(dir, "seg_2_44100.aac").writeText("x")
        LabelWriter().use { w ->
            w.onSegment(a, firstFrame = 100)
            w.onSegment(b, firstFrame = 110)
            w.write(105, 113, SpeakerLabels.speaker(4)) // crosses into the second segment
            w.write(100, 102, SpeakerLabels.BACKGROUND)
        }
        val s = SpeakerLabels.speaker(4)
        val bg = SpeakerLabels.BACKGROUND
        val none = SpeakerLabels.NONE
        assertArrayEquals(byteArrayOf(bg, bg, none, none, none, s, s, s, s, s), a.readBytes())
        assertArrayEquals(byteArrayOf(s, s, s), b.readBytes())
    }

    @Test
    fun labelWriterNeverCreatesFilesForMissingAudio() {
        val orphan = File(dir, "seg_9_44100.spk")
        LabelWriter().use { w ->
            w.onSegment(orphan, 0)
            w.write(0, 10, SpeakerLabels.BACKGROUND)
        }
        assertFalse(orphan.exists())
    }

    @Test
    fun singleOddVoiceprintIsSmoothedAway() {
        val a = SpeakerLabels.speaker(0)
        val b = SpeakerLabels.speaker(1)
        val labels = byteArrayOf(a, b, a, a, b, b)
        SpeakerTagger.smoothFlips(labels)
        assertArrayEquals(byteArrayOf(a, a, a, a, b, b), labels)
    }

    @Test
    fun voiceprintsGroupIntoRunsOfOneVoice() {
        val a = unit(1f, 0.1f, 0f)
        val a2 = unit(0.9f, 0.3f, 0.1f)
        val b = unit(0f, 0.2f, 1f)
        // Two people with no pause between them: A A B B, with a too-short piece in the middle.
        val runs = SpeakerTagger.groupRuns(listOf(a, a2, null, b, b), SpeakerTagger.CHANGE_SIMILARITY)
        assertArrayEquals(intArrayOf(0, 0, -1, 1, 1), runs)
        // One person throughout: one run, so they are matched once, on all of their speech.
        assertArrayEquals(intArrayOf(0, 0, 0), SpeakerTagger.groupRuns(listOf(a, a2, a), SpeakerTagger.CHANGE_SIMILARITY))
        assertArrayEquals(intArrayOf(-1), SpeakerTagger.groupRuns(listOf(null), SpeakerTagger.CHANGE_SIMILARITY))
    }

    @Test
    fun forgottenVoicesStartAfresh() {
        val c = SpeakerClusterer()
        val first = c.assign(unit(1f, 0f, 0f), 0.5f, 1)
        c.clear()
        assertEquals(0, c.count)
        assertNotEquals(first, c.assign(unit(1f, 0f, 0f), 0.5f, 2))
        val slots = ColorSlots()
        slots.slotFor(7, 12, 1)
        slots.slotFor(8, 12, 2)
        slots.clear()
        assertEquals(0, slots.slotFor(9, 12, 3)) // colours are free again
    }

    @Test
    fun timelineSummarisesLabelsPerBucket() {
        val frameMs = 1000.0 / 1024 * 1024 / 44.1 // ~23.2 ms
        val n = 100
        val speakers = ByteArray(n) { i ->
            when {
                i < 40 -> SpeakerLabels.BACKGROUND
                i < 70 -> SpeakerLabels.speaker(2)
                else -> SpeakerLabels.speaker(5)
            }
        }
        val tl = Timeline(listOf(SegmentLevels(0L, frameMs, ByteArray(n) { 100 }, speakers)))
        val labels = tl.labels(0L, tl.endMs, 10)
        assertEquals(SpeakerLabels.BACKGROUND, labels[0])
        assertEquals(SpeakerLabels.speaker(2), labels[5])
        assertEquals(SpeakerLabels.speaker(5), labels[9])
        // Audio recorded with speaker colours off has no labels.
        val plain = Timeline(listOf(SegmentLevels(0L, frameMs, ByteArray(n) { 100 })))
        assertTrue(plain.labels(0L, plain.endMs, 10).all { it == SpeakerLabels.NONE })
    }
}
