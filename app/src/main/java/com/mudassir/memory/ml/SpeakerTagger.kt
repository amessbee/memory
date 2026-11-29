package com.mudassir.memory.ml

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
import kotlin.math.roundToInt

/** What the speaker analyser is doing, for Settings. */
object SpeakerStatus {
    enum class Phase { Off, Loading, Running, Failed }

    data class State(
        val phase: Phase = Phase.Off,
        val voices: Int = 0,
        val msPerVoiceprint: Int = 0,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    internal fun update(change: (State) -> State) = _state.update(change)
}

/**
 * Colours speech by speaker, entirely on the phone:
 * 1. audio is resampled to 16 kHz,
 * 2. Silero VAD finds stretches of speech (and so tells voices from music and noise),
 * 3. each ~1.5 s of speech becomes a voiceprint (3D-Speaker CAM++ embedding),
 * 4. [SpeakerClusterer] groups voiceprints into speakers and [ColorSlots] picks their colours,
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
                        windowSize = 512,
                        maxSpeechDuration = 8f,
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
                when (val job = queue.take()) {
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
            origin = job.firstSample
        }
        expectedSample = job.firstSample + job.samples.size
        val input = FloatArray(job.samples.size) { job.samples[it] / 32768f }
        val x16 = resampler.process(input)
        if (x16.isNotEmpty()) vad.acceptWaveform(x16)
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
            val pieceLabels = ByteArray(pieces) { p ->
                val a = bounds[p]
                val b = bounds[p + 1]
                if (b - a < MIN_PIECE_SAMPLES) return@ByteArray SpeakerLabels.SPEECH
                val voiceprint = embed(samples.copyOfRange(a, b)) ?: return@ByteArray SpeakerLabels.SPEECH
                val speaker = clusterer.assign(voiceprint, config.threshold, now)
                SpeakerLabels.speaker(slots.slotFor(speaker, config.maxColors, now))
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
        // 0.40 separated every voice in the Python prototype, but the app merged a child-like and an adult
        // voice at 0.40 on a real-room recording; 0.45 separates them. Splitting one voice into two colours
        // is less harmful here than merging two people, so lean towards "more speakers".
        const val DEFAULT_THRESHOLD = 0.45f

        private const val PIECE_SAMPLES = MODEL_RATE * 3 / 2 // 1.5 s per voiceprint
        private const val MIN_PIECE_SAMPLES = MODEL_RATE / 2 // shorter than 0.5 s: too little to tell who
        private const val QUEUE_SIZE = 256 // ~12 s of audio
        private const val SAVE_INTERVAL_MS = 5 * 60_000L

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
