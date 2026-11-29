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
 * Runs the real speaker analyser, with the bundled models, at the recorder's 44.1 kHz, and scores it
 * against known speakers (one int32 id per 1024-sample frame, -1 = no speech) on two recordings:
 * - conversation: 152 s, 8 voices (a child-like voice, adults of both sexes, real recordings of
 *   three similar adult men) with music underneath;
 * - realroom: 86 s, 3 synthetic voices taking turns, played through a laptop speaker and recorded
 *   by the phone's microphone across a room.
 * Both are optional test assets in ml/test-assets (see tools/speaker-eval/README.md).
 */
@RunWith(AndroidJUnit4::class)
class SpeakerTaggerDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val testAssets = instrumentation.context.assets

    private fun has(name: String) = testAssets.list("")!!.contains(name)

    private fun pcm(name: String): ShortArray =
        ByteBuffer.wrap(testAssets.open(name).readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            .let { buf -> ShortArray(buf.remaining()).also { buf.get(it) } }

    private fun truth(name: String): IntArray =
        ByteBuffer.wrap(testAssets.open(name).readBytes()).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            .let { buf -> IntArray(buf.remaining()).also { buf.get(it) } }

    /** Runs the analyser over raw 44.1 kHz PCM, faster than real time, and returns one label per frame. */
    private fun analyse(pcm: ShortArray, threshold: Float): Pair<ByteArray, Double> {
        val app = instrumentation.targetContext
        val dir = File(app.cacheDir, "speaker-test").apply { deleteRecursively(); mkdirs() }
        File(dir, "seg_0_44100.aac").writeText("stand-in")
        val labelFile = File(dir, "seg_0_44100.spk")
        val tagger = SpeakerTagger(app.assets, null) { SpeakerTagger.Settings(maxColors = 12, threshold = threshold) }
        val started = SystemClock.elapsedRealtime()
        tagger.start()
        tagger.onSegment(labelFile, 0)
        var i = 0
        while (i < pcm.size) {
            val n = minOf(2048, pcm.size - i)
            while (tagger.pendingJobs > 200) SystemClock.sleep(2) // without dropping audio
            tagger.onPcm(pcm.copyOfRange(i, i + n), n, i.toLong())
            i += n
        }
        tagger.stop()
        tagger.join(120_000)
        val seconds = (SystemClock.elapsedRealtime() - started) / 1000.0
        return labelFile.readBytes() to (pcm.size / 44_100.0) / seconds
    }

    private class Score(val found: Double, val falseSpeech: Double, val purity: Double, val coverage: Double, val colours: Int, val speedup: Double) {
        override fun toString() =
            "speech found ${pct(found)}, background marked as speech ${pct(falseSpeech)}; $colours colours; " +
                "purity ${pct(purity)}, coverage ${pct(coverage)}; ${"%.1f".format(speedup)}x real time; " +
                "${SpeakerStatus.state.value.msPerVoiceprint} ms per voiceprint"

        private fun pct(v: Double) = "${"%.0f".format(v * 100)}%"
    }

    private fun score(labels: ByteArray, truth: IntArray, speedup: Double): Score {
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
        return Score(
            found = found.toDouble() / speech,
            falseSpeech = falseSpeech.toDouble() / background,
            purity = confusion.entries.groupBy { it.key.second }.values.sumOf { g -> g.maxOf { it.value } } / total,
            coverage = confusion.entries.groupBy { it.key.first }.values.sumOf { g -> g.maxOf { it.value } } / total,
            colours = confusion.keys.map { it.second }.toSet().size,
            speedup = speedup,
        )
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

    private fun run(name: String, threshold: Float = SpeakerTagger.DEFAULT_THRESHOLD): Score {
        val (labels, speedup) = analyse(pcm("$name.pcm"), threshold)
        val score = score(labels, truth("$name.truth"), speedup)
        val report = "$name at $threshold: $score\n  ${timeline(labels)}"
        Log.i(TAG, report)
        println(report)
        return score
    }

    @Test
    fun labelsATestConversation() {
        assumeTrue("test conversation not present", has("conversation.pcm") && has("conversation.truth"))
        val s = run("conversation")
        assertTrue("$s", s.found > 0.75)
        assertTrue("$s", s.falseSpeech < 0.10)
        // Purity (a colour = one person) matters more than coverage (a person = one colour): merging the
        // child with an adult hides the moments we're after, an extra colour for one voice doesn't.
        assertTrue("$s", s.purity > 0.95 && s.coverage > 0.85)
        assertTrue("$s", s.colours in 8..12)
        assertTrue("$s", s.speedup > 2) // comfortably faster than real time
    }

    /** The case that used to fail: through a room, the child-like voice merged with an adult. */
    @Test
    fun labelsARealRoomRecording() {
        assumeTrue("room recording not present", has("realroom.pcm") && has("realroom.truth"))
        val s = run("realroom")
        assertTrue("$s", s.purity > 0.95 && s.coverage > 0.85)
        assertTrue("$s", s.colours in 3..4)
        // Neighbouring settings on the slider, logged for tuning.
        run("realroom", SpeakerTagger.DEFAULT_THRESHOLD - 0.05f)
        run("realroom", SpeakerTagger.DEFAULT_THRESHOLD + 0.05f)
    }

    private companion object {
        const val TAG = "SpeakerTaggerDeviceTest"
    }
}
