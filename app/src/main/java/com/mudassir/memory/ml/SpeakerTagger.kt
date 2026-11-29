package com.mudassir.memory.ml

import android.content.Context
import android.content.res.AssetManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.mudassir.memory.audio.AudioConfig
import com.mudassir.memory.audio.RecorderEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/** What the speaker analyser is doing, for Settings. */
object SpeakerStatus {
    enum class Phase { Off, Loading, Running, Failed }

    data class State(
        val phase: Phase = Phase.Off,
        val voices: Int = 0,
        val msPerVoiceprint: Int = 0,
        val error: String? = null,
        /** Off for now because Battery Saver is on. */
        val pausedForBattery: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    internal fun update(change: (State) -> State) = _state.update(change)
}

/** The voices the analyser knows, kept in `voices.bin` so people keep their colour across restarts. */
object VoiceMemory {
    private val generation = AtomicInteger()

    fun file(context: Context) = File(context.noBackupFilesDir, "voices.bin")

    /** Bumped by [forget]; a running analyser notices and starts afresh. */
    val current: Int get() = generation.get()

    /** Forgets every known voice: new speech gets colours as if heard for the first time. */
    fun forget(context: Context) {
        generation.incrementAndGet()
        file(context).delete()
        SpeakerStatus.update { it.copy(voices = 0) }
    }
}

/**
 * Colours speech by speaker, entirely on the phone:
 * 1. audio is resampled to 16 kHz,
 * 2. Silero VAD finds stretches of speech (and so tells voices from music and noise),
 * 3. each ~1.5 s of speech becomes a voiceprint (3D-Speaker CAM++ embedding); consecutive
 *    voiceprints that sound alike are averaged into one per run ([groupRuns]), which tells voices
 *    apart much better than 1.5 s alone,
 * 4. [SpeakerClusterer] matches each run to a known speaker and [ColorSlots] picks their colours,
 * 5. labels are written to the segment's `.spk` file, one byte per audio frame.
 *
 * Runs on its own low-priority thread. The recorder only hands it copies of the audio; if the
 * analyser falls behind, audio is skipped (left unlabelled) rather than ever slowing recording.
 */
class SpeakerTagger(
    private val assets: AssetManager,
    /** Where known voices are kept between runs, so people tend to keep their colour. */
    private val stateFile: File?,
    private val settings: () -> Settings,
) : RecorderEngine.PcmTap {

    data class Settings(val maxColors: Int, val threshold: Float)

    private sealed interface Job {
        class Segment(val file: File, val firstFrame: Long) : Job
        class Pcm(val samples: ShortArray, val firstSample: Long) : Job
        data object Stop : Job
    }

    private val queue = ArrayBlockingQueue<Job>(QUEUE_SIZE)
    private var thread: Thread? = null

    private val clusterer = SpeakerClusterer()
    private val slots = ColorSlots()
    private val labels = LabelWriter()
    private val resampler = Resampler(AudioConfig.SAMPLE_RATE, MODEL_RATE)
    private lateinit var vad: Vad
    private lateinit var extractor: SpeakerEmbeddingExtractor

    /** Global (recording-rate) sample where the VAD's sample 0 is. */
    private var origin = 0L
    /** The VAD is fed exactly one window at a time, as the models were tuned (tools/speaker-eval). */
    private val window = FloatArray(VAD_WINDOW)
    private var windowFill = 0
    private var memoryGeneration = VoiceMemory.current
    private var expectedSample = -1L
    private var lastSaveMs = 0L
    private var avgEmbedMs = 0.0

    fun start() {
        thread = Thread(::run, "memory-speakers").also { it.start() }
    }

    /** Finishes speech in progress, saves known voices and frees the models, in the background. */
    fun stop() = offer(Job.Stop)

    /** Audio chunks waiting to be analysed (tests feed faster than real time and wait on this). */
    val pendingJobs: Int get() = queue.size

    /** Waits for the analyser to finish after [stop] (tests). */
    fun join(timeoutMs: Long) = thread?.join(timeoutMs)

    override fun onSegment(labelFile: File, firstFrame: Long) = offer(Job.Segment(labelFile, firstFrame))

    override fun onPcm(pcm: ShortArray, n: Int, firstSample: Long) {
        // Never block the recorder: if the queue is full, this chunk simply isn't analysed.
        queue.offer(Job.Pcm(pcm.copyOf(n), firstSample))
    }

    /** For jobs that must not be lost: make room by dropping the oldest audio. */
    private fun offer(job: Job) {
        while (!queue.offer(job)) queue.poll()
    }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        SpeakerStatus.update { SpeakerStatus.State(phase = SpeakerStatus.Phase.Loading) }
        try {
            val started = SystemClock.elapsedRealtime()
            vad = Vad(
                assets,
                VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = VAD_MODEL,
                        threshold = 0.4f,
                        minSilenceDuration = 0.3f,
                        minSpeechDuration = 0.25f,
                        windowSize = VAD_WINDOW,
                        maxSpeechDuration = MAX_SPEECH_S,
                    ),
                    sampleRate = MODEL_RATE,
                    numThreads = 1,
                ),
            )
            extractor = SpeakerEmbeddingExtractor(
                assets,
                SpeakerEmbeddingExtractorConfig(model = SPEAKER_MODEL, numThreads = 1),
            )
            loadState()
            Log.i(TAG, "Models ready in ${SystemClock.elapsedRealtime() - started} ms")
        } catch (t: Throwable) {
            Log.e(TAG, "Could not load speech models", t)
            SpeakerStatus.update { it.copy(phase = SpeakerStatus.Phase.Failed, error = t.message ?: t.javaClass.simpleName) }
            return
        }
        SpeakerStatus.update { it.copy(phase = SpeakerStatus.Phase.Running, voices = clusterer.count) }
        try {
            while (true) {
                val job = queue.take()
                checkForgotten()
                when (job) {
                    is Job.Stop -> break
                    is Job.Segment -> labels.onSegment(job.file, job.firstFrame)
                    is Job.Pcm -> process(job)
                }
            }
            vad.flush()
            handleSpeech()
        } catch (t: Throwable) {
            Log.e(TAG, "Speaker analysis stopped", t)
            SpeakerStatus.update { it.copy(phase = SpeakerStatus.Phase.Failed, error = t.message ?: t.javaClass.simpleName) }
        } finally {
            checkForgotten()
            saveState()
            labels.close()
            runCatching { vad.release() }
            runCatching { extractor.release() }
            SpeakerStatus.update { if (it.phase == SpeakerStatus.Phase.Failed) it else it.copy(phase = SpeakerStatus.Phase.Off) }
        }
    }

    private fun process(job: Job.Pcm) {
        if (job.firstSample != expectedSample) {
            // A gap (skipped audio, or recording restarted): finish what we had and start afresh.
            vad.flush()
            handleSpeech()
            vad.reset()
            resampler.reset()
            windowFill = 0
            origin = job.firstSample
        }
        expectedSample = job.firstSample + job.samples.size
        val input = FloatArray(job.samples.size) { job.samples[it] / 32768f }
        val x16 = resampler.process(input)
        var i = 0
        while (i < x16.size) {
            val n = minOf(VAD_WINDOW - windowFill, x16.size - i)
            System.arraycopy(x16, i, window, windowFill, n)
            windowFill += n
            i += n
            if (windowFill == VAD_WINDOW) {
                vad.acceptWaveform(window.copyOf())
                windowFill = 0
            }
        }
        // Show what was just heard straight away; speakers are filled in when the speech ends.
        labels.write(
            frameOf(job.firstSample),
            frameOf(expectedSample),
            if (vad.isSpeechDetected()) SpeakerLabels.SPEECH else SpeakerLabels.BACKGROUND,
        )
        handleSpeech()
        val now = System.currentTimeMillis()
        if (now - lastSaveMs > SAVE_INTERVAL_MS) saveState()
    }

    /** Labels every finished stretch of speech the VAD has found. */
    private fun handleSpeech() {
        while (!vad.empty()) {
            val segment = vad.front()
            vad.pop()
            val samples = segment.samples
            val start = segment.start
            val n = samples.size
            val pieces = maxOf(1, (n.toDouble() / PIECE_SAMPLES).roundToInt())
            val bounds = IntArray(pieces + 1) { (it.toLong() * n / pieces).toInt() }
            val now = System.currentTimeMillis()
            val config = settings()
            val prints = List(pieces) { p ->
                val a = bounds[p]
                val b = bounds[p + 1]
                if (b - a < MIN_PIECE_SAMPLES) null else embed(samples.copyOfRange(a, b))?.let(Vectors::normalized)
            }
            val runs = groupRuns(prints, CHANGE_SIMILARITY)
            val pieceLabels = ByteArray(pieces) { SpeakerLabels.SPEECH } // too short to tell who
            for (run in 0..(runs.maxOrNull() ?: -1)) {
                val members = runs.indices.filter { runs[it] == run }
                val sum = FloatArray(prints[members.first()]!!.size)
                for (p in members) prints[p]!!.forEachIndexed { k, v -> sum[k] += v }
                val speaker = clusterer.assign(sum, config.threshold, now)
                val label = SpeakerLabels.speaker(slots.slotFor(speaker, config.maxColors, now))
                for (p in members) pieceLabels[p] = label
            }
            smoothFlips(pieceLabels)
            for (p in 0 until pieces) {
                labels.write(modelFrame(start + bounds[p]), modelFrame(start + bounds[p + 1]), pieceLabels[p])
            }
            // The pause after speech was shown as "speech" while the VAD made sure it had ended.
            if (!vad.isSpeechDetected()) labels.write(modelFrame(start + n), frameOf(expectedSample), SpeakerLabels.BACKGROUND)
            SpeakerStatus.update { it.copy(voices = clusterer.count, msPerVoiceprint = avgEmbedMs.roundToInt()) }
        }
    }

    private fun embed(samples: FloatArray): FloatArray? {
        val started = SystemClock.elapsedRealtime()
        val stream = extractor.createStream()
        try {
            stream.acceptWaveform(samples, MODEL_RATE)
            stream.inputFinished()
            if (!extractor.isReady(stream)) return null
            return extractor.compute(stream)
        } finally {
            stream.release()
            val ms = (SystemClock.elapsedRealtime() - started).toDouble()
            avgEmbedMs = if (avgEmbedMs == 0.0) ms else avgEmbedMs * 0.9 + ms * 0.1
        }
    }

    /** Starts afresh if the user tapped Forget voices. */
    private fun checkForgotten() {
        val generation = VoiceMemory.current
        if (generation == memoryGeneration) return
        memoryGeneration = generation
        clusterer.clear()
        slots.clear()
        saveState()
        SpeakerStatus.update { it.copy(voices = 0) }
    }

    private fun frameOf(globalSample: Long): Long = globalSample / AudioConfig.SAMPLES_PER_FRAME

    private fun modelFrame(modelSample: Long): Long =
        frameOf(origin + modelSample * AudioConfig.SAMPLE_RATE / MODEL_RATE)

    private fun loadState() {
        val file = stateFile ?: return
        if (!file.isFile) return
        runCatching {
            DataInputStream(file.inputStream().buffered()).use {
                clusterer.load(it)
                slots.load(it)
            }
        }.onFailure { Log.w(TAG, "Ignoring saved voices", it) }
    }

    private fun saveState() {
        lastSaveMs = System.currentTimeMillis()
        val file = stateFile ?: return
        runCatching {
            val tmp = File(file.path + ".tmp")
            DataOutputStream(tmp.outputStream().buffered()).use {
                clusterer.save(it)
                slots.save(it)
            }
            tmp.renameTo(file)
        }.onFailure { Log.w(TAG, "Could not save voices", it) }
    }

    companion object {
        private const val TAG = "SpeakerTagger"
        const val VAD_MODEL = "ml/silero_vad_v5.onnx"
        const val SPEAKER_MODEL = "ml/speaker_campplus.onnx"
        const val MODEL_RATE = 16_000

        /**
         * How similar a run of speech must be to a known voice to count as that person. Tuned with
         * tools/speaker-eval on both test recordings: 0.50 separates all 3 voices of the room recording
         * (0.45 merges the child-like voice with an adult) and keeps the 8-voice conversation pure,
         * with a few voices getting a second colour. Splitting one person into two colours is less
         * harmful here than merging two people.
         */
        const val DEFAULT_THRESHOLD = 0.50f
        const val MIN_THRESHOLD = 0.40f
        const val MAX_THRESHOLD = 0.60f

        /** Below this, the next 1.5 s sounds like someone else (same voice: ~0.55-0.85; a change: ~0.25-0.40). */
        internal const val CHANGE_SIMILARITY = 0.40f

        private const val VAD_WINDOW = 512
        /** Speech is cut after this long even without a pause, so colours appear within a few seconds. */
        private const val MAX_SPEECH_S = 5f
        private const val PIECE_SAMPLES = MODEL_RATE * 3 / 2 // 1.5 s per voiceprint
        private const val MIN_PIECE_SAMPLES = MODEL_RATE / 2 // shorter than 0.5 s: too little to tell who
        private const val QUEUE_SIZE = 256 // ~12 s of audio
        private const val SAVE_INTERVAL_MS = 5 * 60_000L

        /**
         * Splits a stretch of speech into runs of one voice. Each voiceprint joins the run before it if it
         * is at least [change] similar to that run's average, otherwise it starts a new run. Returns the
         * run number per voiceprint, or -1 where there is none (too short).
         */
        internal fun groupRuns(prints: List<FloatArray?>, change: Float): IntArray {
            val runs = IntArray(prints.size) { -1 }
            var run = -1
            var sum: FloatArray? = null
            for ((i, print) in prints.withIndex()) {
                if (print == null) continue
                val current = sum
                if (current != null && Vectors.similarity(print, current) >= change) {
                    for (k in current.indices) current[k] += print[k]
                } else {
                    run++
                    sum = print.copyOf()
                }
                runs[i] = run
            }
            return runs
        }

        /** A single voiceprint that disagrees with the same speaker on both sides is most likely wrong. */
        internal fun smoothFlips(labels: ByteArray) {
            for (i in 1 until labels.size - 1) {
                val before = labels[i - 1]
                if (before == labels[i + 1] && labels[i] != before && SpeakerLabels.slotOf(before.toInt()) >= 0) {
                    labels[i] = before
                }
            }
        }
    }
}
