package com.mudassir.memory.ml

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Runs the real speaker analyser, with the bundled models, on a 152 s test conversation (8 voices:
 * a child-like voice, adults of both sexes, real recordings of three similar adult men; music
 * underneath) at the recorder's 44.1 kHz, and scores the result against the known speakers.
 */
@RunWith(AndroidJUnit4::class)
class SpeakerTaggerDeviceTest {
    /** Runs the analyser over raw 44.1 kHz PCM and returns the labels, one per frame. */
    private fun analyse(pcm: ShortArray, settings: SpeakerTagger.Settings): ByteArray {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(app.cacheDir, "speaker-test").apply { deleteRecursively(); mkdirs() }
        File(dir, "seg_0_44100.aac").writeText("stand-in")
        val labelFile = File(dir, "seg_0_44100.spk")
        val tagger = SpeakerTagger(app.assets, null) { settings }
        tagger.start()
        tagger.onSegment(labelFile, 0)
        var i = 0
        while (i < pcm.size) {
            val n = minOf(2048, pcm.size - i)
            while (tagger.pendingJobs > 200) SystemClock.sleep(2)
            tagger.onPcm(pcm.copyOfRange(i, i + n), n, i.toLong())
            i += n
        }
        tagger.stop()
        tagger.join(120_000)
        return labelFile.readBytes()
    }

    /** One character per ~0.5 s: _ background, ? speech, A-L voice colours. */
    private fun timeline(labels: ByteArray): String = buildString {
        for (i in labels.indices step 22) {
            val chunk = labels.copyOfRange(i, minOf(labels.size, i + 22)).map { it.toInt() }
            val best = chunk.maxBy { v -> (if (v >= SpeakerLabels.FIRST_SPEAKER) 1000 else 0) + chunk.count { it == v } }
            append(
                when (best) {
                    0 -> '.'
                    1 -> '_'
                    2 -> '?'
                    else -> 'A' + (best - SpeakerLabels.FIRST_SPEAKER)
                },
            )
        }
    }

    /** A real recording from the phone's microphone (optional test asset), printed as a timeline. */
    @Test
    fun labelsARealRoomRecording() {
        val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
        assumeTrue("room recording not present", testAssets.list("")!!.contains("realroom.pcm"))
        val pcm = ByteBuffer.wrap(testAssets.open("realroom.pcm").readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            .let { buf -> ShortArray(buf.remaining()).also { buf.get(it) } }
        for (threshold in listOf(0.4f, SpeakerTagger.DEFAULT_THRESHOLD)) {
            val line = timeline(analyse(pcm, SpeakerTagger.Settings(12, threshold)))
            Log.i("SpeakerTaggerDeviceTest", "room $threshold: $line")
        }
    }

    @Test
    fun labelsATestConversation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val testAssets = instrumentation.context.assets
        assumeTrue("test conversation not present", testAssets.list("")!!.contains("conversation.pcm"))

        val pcm = ByteBuffer.wrap(testAssets.open("conversation.pcm").readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            .let { buf -> ShortArray(buf.remaining()).also { buf.get(it) } }
        val truth = ByteBuffer.wrap(testAssets.open("conversation.truth").readBytes()).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            .let { buf -> IntArray(buf.remaining()).also { buf.get(it) } }

        val dir = File(app.cacheDir, "speaker-test").apply { deleteRecursively(); mkdirs() }
        File(dir, "seg_0_44100.aac").writeText("stand-in")
        val labelFile = File(dir, "seg_0_44100.spk")

        val tagger = SpeakerTagger(app.assets, null) {
            SpeakerTagger.Settings(maxColors = 12, threshold = SpeakerTagger.DEFAULT_THRESHOLD)
        }
        val started = SystemClock.elapsedRealtime()
        tagger.start()
        tagger.onSegment(labelFile, 0)
        var i = 0
        while (i < pcm.size) {
            val n = minOf(2048, pcm.size - i)
            while (tagger.pendingJobs > 200) SystemClock.sleep(2) // faster than real time, without dropping audio
            tagger.onPcm(pcm.copyOfRange(i, i + n), n, i.toLong())
            i += n
        }
        tagger.stop()
        tagger.join(120_000)
        val seconds = (SystemClock.elapsedRealtime() - started) / 1000.0
        val audioSeconds = pcm.size / 44_100.0

        val labels = labelFile.readBytes()
        val frames = minOf(labels.size, truth.size)
        var speech = 0
        var found = 0
        var background = 0
        var falseSpeech = 0
        val confusion = HashMap<Pair<Int, Int>, Int>() // (true speaker, label) -> frames
        for (f in 0 until frames) {
            val label = labels[f].toInt()
            val isSpeech = label >= SpeakerLabels.SPEECH
            if (truth[f] >= 0) {
                speech++
                if (isSpeech) found++
                if (SpeakerLabels.slotOf(label) >= 0) confusion.merge(truth[f] to label, 1, Int::plus)
            } else {
                background++
                if (isSpeech) falseSpeech++
            }
        }
        val total = confusion.values.sum().toDouble()
        val purity = confusion.entries.groupBy { it.key.second }.values.sumOf { g -> g.maxOf { it.value } } / total
        val coverage = confusion.entries.groupBy { it.key.first }.values.sumOf { g -> g.maxOf { it.value } } / total
        val colours = confusion.keys.map { it.second }.toSet().size
        val report = "audio ${"%.0f".format(audioSeconds)} s analysed in ${"%.1f".format(seconds)} s " +
            "(${"%.1f".format(audioSeconds / seconds)}x real time); speech found ${100 * found / speech}%, " +
            "background marked as speech ${100 * falseSpeech / background}%; $colours colours for 8 speakers; " +
            "purity ${"%.0f".format(purity * 100)}%, coverage ${"%.0f".format(coverage * 100)}%; " +
            "${SpeakerStatus.state.value.msPerVoiceprint} ms per voiceprint"
        Log.i("SpeakerTaggerDeviceTest", report)
        println(report)

        assertTrue(report, found.toDouble() / speech > 0.75)
        assertTrue(report, falseSpeech.toDouble() / background < 0.10)
        // Purity (a colour = one person) matters more than coverage (a person = one colour): merging the
        // child with an adult hides the moments we're after, an extra colour for one voice doesn't.
        assertTrue(report, purity > 0.90 && coverage > 0.80)
        assertTrue(report, colours in 6..12)
        assertTrue(report, audioSeconds / seconds > 2) // comfortably faster than real time
    }
}
