package com.mudassir.memory.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import java.io.File
import kotlin.math.abs
import kotlin.math.max

/**
 * Continuously records the microphone on its own thread. A single AAC encoder runs for the whole
 * session, so audio is seamless across block boundaries; only the output file changes.
 *
 * AudioRecord does not take audio focus, so music and videos keep playing, and the microphone
 * still hears whatever is around the phone.
 */
class RecorderEngine(
    private val store: SegmentStore,
    private val blockMs: () -> Long,
    private val listener: Listener,
) {
    interface Listener {
        fun onMicAvailable(available: Boolean)
        fun onLevel(level: Float)
        fun onFatalError(message: String)

        /** A new block started or old blocks moved to the trash. Called on the recording thread. */
        fun onStorageChanged()
    }

    /**
     * Receives a copy of the audio as it is recorded (used for speaker recognition). Called on the
     * recording thread, so implementations must return immediately.
     */
    interface PcmTap {
        /** Audio from global frame [firstFrame] on belongs to the segment whose labels go in [labelFile]. */
        fun onSegment(labelFile: File, firstFrame: Long)

        /** [n] samples, the first of which is sample number [firstSample] since recording started. */
        fun onPcm(pcm: ShortArray, n: Int, firstSample: Long)
    }

    /** Attach or detach at any time. Frame i of every segment is global frame (firstFrame + i). */
    @Volatile var tap: PcmTap? = null

    @Volatile private var running = false
    @Volatile private var record: AudioRecord? = null

    fun start() {
        if (running) return
        running = true
        Thread({ loop() }, "memory-recorder").start()
    }

    /** Non-blocking; the recording thread finishes within one read (~50 ms). */
    fun requestStop() {
        running = false
        runCatching { record?.stop() }
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val sampleRate = AudioConfig.SAMPLE_RATE
        val encoder = try {
            AacEncoder(sampleRate, AudioConfig.CHANNELS, AudioConfig.BIT_RATE)
        } catch (e: Exception) {
            Log.e(TAG, "AAC encoder unavailable", e)
            listener.onFatalError("audio encoder unavailable")
            return
        }
        val pcm = ShortArray(PCM_CHUNK_SAMPLES)
        var writer: SegmentWriter? = null
        var bucketPeak = 0
        var bucketCount = 0
        var meterPeak = 0
        var lastFlush = 0L
        var lastMeter = 0L
        var lastCleanup = 0L
        var micAvailable: Boolean? = null
        // Level frames are counted from the start of recording, so a segment's frame 0 is
        // global frame (samples recorded before it) / SAMPLES_PER_FRAME.
        var totalSamples = 0L
        var segmentFirstFrame = 0L
        var lastTap: PcmTap? = null
        try {
            while (running) {
                val rec = record ?: openRecord(sampleRate).also { record = it }
                if (rec == null) {
                    if (micAvailable != false) {
                        micAvailable = false
                        listener.onMicAvailable(false)
                    }
                    Thread.sleep(2_000)
                    continue
                }
                val n = rec.read(pcm, 0, pcm.size)
                if (n < 0) {
                    Log.w(TAG, "AudioRecord.read returned $n; reopening")
                    closeRecord()
                    if (running) Thread.sleep(500)
                    continue
                }
                if (n == 0) continue
                if (micAvailable != true) {
                    micAvailable = true
                    listener.onMicAvailable(true)
                }

                val now = System.currentTimeMillis()
                // The samples just read started roughly one buffer ago.
                val chunkStart = now - n * 1000L / sampleRate
                val block = blockMs()
                val current = writer
                // Decide by chunkStart, not now: a new file starting at chunkStart must land in the new block,
                // or the next read would see a block change again and open yet another file.
                val out = if (current == null || Blocks.index(chunkStart, block) != Blocks.index(current.startMs, block)) {
                    current?.close()
                    SegmentWriter.open(store, chunkStart, sampleRate).also {
                        writer = it
                        segmentFirstFrame = totalSamples / AudioConfig.SAMPLES_PER_FRAME
                        lastTap = null // tell the tap about the new segment below
                        store.cleanup(now, block)
                        lastCleanup = now
                        listener.onStorageChanged()
                    }
                } else {
                    current
                }
                val activeTap = tap
                if (activeTap !== lastTap) {
                    activeTap?.onSegment(out.speakerFile, segmentFirstFrame)
                    lastTap = activeTap
                }
                activeTap?.onPcm(pcm, n, totalSamples)

                for (i in 0 until n) {
                    val amplitude = abs(pcm[i].toInt())
                    if (amplitude > bucketPeak) bucketPeak = amplitude
                    if (++bucketCount == AudioConfig.SAMPLES_PER_FRAME) {
                        out.writeLevel(Levels.fromPeak(bucketPeak))
                        if (bucketPeak > meterPeak) meterPeak = bucketPeak
                        bucketPeak = 0
                        bucketCount = 0
                    }
                }
                encoder.encode(pcm, n) { frame, length -> out.writeFrame(frame, length) }
                totalSamples += n

                if (now - lastFlush >= FLUSH_INTERVAL_MS) {
                    out.flush()
                    lastFlush = now
                }
                if (now - lastMeter >= METER_INTERVAL_MS) {
                    listener.onLevel(Levels.fromPeak(meterPeak) / 255f)
                    meterPeak = 0
                    lastMeter = now
                }
                if (now - lastCleanup >= CLEANUP_INTERVAL_MS) {
                    if (store.cleanup(now, block) > 0) listener.onStorageChanged()
                    lastCleanup = now
                }
            }
        } catch (_: InterruptedException) {
            // Stopping.
        } catch (e: Exception) {
            Log.e(TAG, "Recording failed", e)
            if (running) listener.onFatalError(e.message ?: e.javaClass.simpleName)
        } finally {
            closeRecord()
            runCatching { writer?.close() }
            runCatching { encoder.release() }
        }
    }

    @SuppressLint("MissingPermission") // Checked by RecorderService before starting.
    private fun openRecord(sampleRate: Int): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return null
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuffer * 4, sampleRate * 2), // ~1 s of slack
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not create AudioRecord", e)
            return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return null
        }
        try {
            rec.startRecording()
        } catch (e: Exception) {
            rec.release()
            return null
        }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            rec.release()
            return null
        }
        return rec
    }

    private fun closeRecord() {
        val rec = record ?: return
        record = null
        runCatching { rec.stop() }
        rec.release()
    }

    private companion object {
        const val TAG = "RecorderEngine"
        const val PCM_CHUNK_SAMPLES = 2048 // ~46 ms
        const val FLUSH_INTERVAL_MS = 250L
        const val METER_INTERVAL_MS = 100L
        const val CLEANUP_INTERVAL_MS = 15_000L
    }
}
