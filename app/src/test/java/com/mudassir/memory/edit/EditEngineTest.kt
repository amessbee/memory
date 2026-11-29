package com.mudassir.memory.edit

import com.mudassir.memory.ml.Resampler
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class EditEngineTest {
    private lateinit var dir: File
    private var count = 0

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("memory-edit-test").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun source(samples: ShortArray): PcmSource =
        PcmWriter(File(dir, "s${count++}.pcm")).apply { write(samples, 0, samples.size) }.finish()

    private fun source(samples: FloatArray): PcmSource =
        PcmWriter(File(dir, "s${count++}.pcm")).apply { write(samples, samples.size) }.finish()

    private fun doc(source: PcmSource) = AudioDoc(listOf(Piece(source, 0, source.length)))

    private fun AudioDoc.all(): ShortArray = ShortArray(length.toInt()).also { read(0, it, 0, it.size) }

    private fun AudioDoc.floats(): FloatArray = all().let { s -> FloatArray(s.size) { s[it] / 32768f } }

    private fun tone(freq: Double, seconds: Double, amplitude: Double = 0.5) =
        FloatArray((EDIT_RATE * seconds).toInt()) { (amplitude * sin(2 * PI * freq * it / EDIT_RATE)).toFloat() }

    private fun render(input: FloatArray, effect: Effect): FloatArray {
        val d = doc(source(input))
        val writer = PcmWriter(File(dir, "out${count++}.pcm"))
        Renderer.render(d, 0, d.length, effect, writer)
        return doc(writer.finish()).floats()
    }

    private fun rms(x: FloatArray, from: Int = 0, to: Int = x.size) =
        sqrt((from until to).sumOf { x[it].toDouble() * x[it] } / (to - from))

    private fun db(ratio: Double) = 20 * log10(ratio)

    /** Frequency from upward zero crossings, ignoring the edges. */
    private fun frequency(x: FloatArray): Double {
        val from = x.size / 5
        val to = x.size * 4 / 5
        var crossings = 0
        for (i in from + 1 until to) if (x[i - 1] < 0 && x[i] >= 0) crossings++
        return crossings * EDIT_RATE.toDouble() / (to - from)
    }

    @Test
    fun piecesCutKeepAndPasteWithoutCopyingAudio() {
        val a = source(ShortArray(1000) { it.toShort() })
        val b = source(ShortArray(100) { (5000 + it).toShort() })
        val d = doc(a)
        val cut = d.delete(100, 200)
        assertEquals(900, cut.length)
        val buf = ShortArray(3)
        cut.read(99, buf, 0, 3)
        assertArrayEquals(shortArrayOf(99, 200, 201), buf) // across the join
        assertArrayEquals(ShortArray(10) { (10 + it).toShort() }, d.keep(10, 20).all())
        val pasted = cut.insert(50, doc(b).slice(0, 3))
        assertEquals(903, pasted.length)
        pasted.read(49, buf, 0, 3)
        assertArrayEquals(shortArrayOf(49, 5000, 5001), buf)
        val replaced = d.replace(0, 900, doc(b).slice(0, 100))
        assertEquals(200, replaced.length)
        assertEquals(5000.toShort(), replaced.all()[0])
        assertEquals(900.toShort(), replaced.all()[100])
        assertEquals(3, cut.read(897, ShortArray(10), 0, 10)) // stops at the end
        assertEquals(d.length, 1000) // the original is untouched: that's what undo relies on
    }

    @Test
    fun peaksComeFromStoredLevelsOrSamples() {
        val quietThenLoud = ShortArray(EDIT_RATE) { if (it < EDIT_RATE / 2) 30 else 20_000 }
        val d = doc(source(quietThenLoud))
        val coarse = d.peaks(0, d.length, 2)
        assertTrue(coarse[0] < 0.3f && coarse[1] > 0.9f)
        val fine = d.peaks(EDIT_RATE / 2L - 100, EDIT_RATE / 2L + 100, 4) // 50 samples per bucket
        assertTrue(fine[0] < 0.3f && fine[3] > 0.9f)
        assertEquals(-1f, d.peaks(d.length, d.length + 1000, 3)[1]) // past the end
    }

    @Test
    fun volumeAndNormalize() {
        val input = tone(300.0, 1.0, amplitude = 0.1)
        val louder = render(input, Gain(6.0))
        assertEquals(0.2, rms(louder) * sqrt(2.0), 0.01)
        val loud = render(tone(300.0, 1.0, amplitude = 0.8), Gain(12.0))
        assertTrue("never beyond full scale", loud.all { abs(it) <= 1f })
        val normalized = render(input, Normalize(-1.0))
        assertEquals(10.0.pow(-1.0 / 20), normalized.maxOf { abs(it) }.toDouble(), 0.005)
    }

    @Test
    fun loudnessBringsQuietPartsUp() {
        val input = tone(300.0, 1.0, amplitude = 0.02) + tone(300.0, 1.0, amplitude = 0.6)
        val out = render(input, Loudness(strong = true))
        val before = db(rms(input, EDIT_RATE, 2 * EDIT_RATE) / rms(input, 0, EDIT_RATE))
        val after = db(rms(out, EDIT_RATE, 2 * EDIT_RATE) / rms(out, 0, EDIT_RATE))
        assertTrue("loud/quiet gap shrinks: $before dB -> $after dB", after < before - 10)
        assertTrue(rms(out, 0, EDIT_RATE) > rms(input, 0, EDIT_RATE) * 3)
    }

    @Test
    fun fadesStartAndEndAtSilence() {
        val input = FloatArray(40_000) { 0.5f }
        val fadeIn = render(input, Fade(fadeIn = true))
        assertTrue(abs(fadeIn.first()) < 0.001f && abs(fadeIn.last() - 0.5f) < 0.001f)
        val fadeOut = render(input, Fade(fadeIn = false))
        assertTrue(abs(fadeOut.first() - 0.5f) < 0.001f && abs(fadeOut.last()) < 0.001f)
        assertTrue(render(input, Silence()).all { it == 0f })
    }

    @Test
    fun speedChangesLengthNotPitch() {
        val input = tone(440.0, 2.0)
        val fast = render(input, Speed(2.0))
        assertEquals(input.size / 2.0, fast.size.toDouble(), 2.0)
        assertEquals(440.0, frequency(fast), 440 * 0.03)
        val slow = render(input, Speed(0.5))
        assertEquals(input.size * 2.0, slow.size.toDouble(), 2.0)
        assertEquals(440.0, frequency(slow), 440 * 0.03)
        assertEquals(rms(input), rms(slow, slow.size / 5, slow.size * 4 / 5), 0.05) // no dips or bumps
    }

    @Test
    fun pitchChangesPitchNotLength() {
        val input = tone(440.0, 2.0)
        for (semitones in listOf(12.0, 4.0, -5.0, -12.0)) {
            val out = render(input, Pitch(semitones))
            assertEquals("length at $semitones", input.size, out.size)
            val expected = 440 * 2.0.pow(semitones / 12)
            assertEquals("frequency at $semitones", expected, frequency(out), expected * 0.03)
        }
    }

    @Test
    fun noiseReductionLowersNoiseAndKeepsTheVoice() {
        val random = Random(5)
        val noise = FloatArray(2 * EDIT_RATE) { (random.nextFloat() - 0.5f) * 0.04f }
        val voice = tone(400.0, 1.0, amplitude = 0.4)
        val input = FloatArray(noise.size) { noise[it] + if (it >= EDIT_RATE) voice[it - EDIT_RATE] else 0f }
        val out = render(input, NoiseReduction(1))
        assertEquals(input.size, out.size)
        val noiseDrop = db(rms(out, EDIT_RATE / 4, EDIT_RATE * 3 / 4) / rms(input, EDIT_RATE / 4, EDIT_RATE * 3 / 4))
        assertTrue("noise lowered by $noiseDrop dB", noiseDrop < -10)
        val voiceChange = db(rms(out, EDIT_RATE * 5 / 4, EDIT_RATE * 7 / 4) / rms(input, EDIT_RATE * 5 / 4, EDIT_RATE * 7 / 4))
        assertTrue("voice changed by $voiceChange dB", abs(voiceChange) < 1.5)
    }

    @Test
    fun reverseRunsBackwards() {
        val d = doc(source(ShortArray(40_000) { (it % 30_000).toShort() }))
        val writer = PcmWriter(File(dir, "rev.pcm"))
        Renderer.reverse(d, 100, 40_000, writer)
        val out = doc(writer.finish()).all()
        assertEquals(39_900, out.size)
        assertEquals((39_999 % 30_000).toShort(), out[0])
        assertEquals(100.toShort(), out.last())
    }

    @Test
    fun resamplerUpsamplesCleanly() {
        val r = Resampler(500, 1000)
        val input = FloatArray(5000) { (0.5 * sin(2 * PI * 50 * it / 500)).toFloat() }
        val out = r.process(input)
        assertEquals(10_000.0, out.size.toDouble(), 40.0)
        assertEquals(0.5 / sqrt(2.0), rms(out, 200, out.size - 200), 0.01) // full level, no imaging boost
    }
}
