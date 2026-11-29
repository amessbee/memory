package com.mudassir.memory.edit

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/** The editor's save path on real codecs: edited audio -> AAC in .m4a -> decoded back. */
@RunWith(AndroidJUnit4::class)
class AudioCodecDeviceTest {
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "codec-test")

    @Before
    fun setUp() {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun frequency(x: ShortArray, from: Int, to: Int): Double {
        var crossings = 0
        for (i in from + 1 until to) if (x[i - 1] < 0 && x[i] >= 0) crossings++
        return crossings * EDIT_RATE.toDouble() / (to - from)
    }

    /** How long saving and opening take: a minute of audio each way, logged for comparison between phones. */
    @Test
    fun savingAndOpeningAreFasterThanRealTime() {
        val random = java.util.Random(3)
        val minute = ShortArray(60 * EDIT_RATE) {
            (8_000 * sin(2 * PI * 300 * it / EDIT_RATE) + random.nextGaussian() * 1_000).toInt().toShort()
        }
        val source = PcmWriter(File(dir, "m.pcm")).apply { write(minute, 0, minute.size) }.finish()
        val doc = AudioDoc(listOf(Piece(source, 0, source.length)))
        val m4a = File(dir, "minute.m4a")
        val t0 = android.os.SystemClock.elapsedRealtime()
        AudioCodec.encodeM4a(doc, m4a)
        val t1 = android.os.SystemClock.elapsedRealtime()
        var n = 0
        AudioCodec.decode(m4a, { PcmWriter(File(dir, "back${n++}.pcm")) })
        val t2 = android.os.SystemClock.elapsedRealtime()
        val report = "60 s of audio: saving ${t1 - t0} ms (${60_000 / (t1 - t0).coerceAtLeast(1)}x real time), " +
            "opening ${t2 - t1} ms (${60_000 / (t2 - t1).coerceAtLeast(1)}x real time)"
        android.util.Log.i("AudioCodecDeviceTest", report)
        assertTrue(report, t1 - t0 < 30_000 && t2 - t1 < 30_000)
    }

    @Test
    fun editedAudioSurvivesSavingAndReopening() {
        val tone = ShortArray(3 * EDIT_RATE) { (12_000 * sin(2 * PI * 440 * it / EDIT_RATE)).toInt().toShort() }
        val source = PcmWriter(File(dir, "a.pcm")).apply { write(tone, 0, tone.size) }.finish()
        // An edited document: the middle second cut out, so two pieces.
        val doc = AudioDoc(listOf(Piece(source, 0, source.length))).delete(EDIT_RATE.toLong(), 2L * EDIT_RATE)

        val m4a = File(dir, "out.m4a")
        val ms = AudioCodec.encodeM4a(doc, m4a)
        assertEquals(2000, ms)
        assertTrue(m4a.length() > 10_000)

        var n = 0
        val back = AudioCodec.decode(m4a, { PcmWriter(File(dir, "b${n++}.pcm")) })
        val samples = ShortArray(back.length.toInt()).also { back.read(0, it, 0, it.size) }
        // AAC adds a little silence at the start (encoder delay); the rest is all there.
        assertEquals(2.0 * EDIT_RATE, samples.size.toDouble(), 0.1 * EDIT_RATE)
        assertEquals(440.0, frequency(samples, EDIT_RATE / 4, samples.size - EDIT_RATE / 4), 5.0)
        val rms = sqrt((EDIT_RATE / 4 until EDIT_RATE * 3 / 4).sumOf { samples[it].toDouble() * samples[it] } / (EDIT_RATE / 2))
        assertEquals(12_000 / sqrt(2.0), rms, 12_000 * 0.1)
    }
}
