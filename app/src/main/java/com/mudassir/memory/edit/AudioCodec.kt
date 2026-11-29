package com.mudassir.memory.edit

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.mudassir.memory.audio.AacEncoder
import com.mudassir.memory.audio.Adts
import com.mudassir.memory.audio.AudioConfig
import com.mudassir.memory.audio.M4aWriter
import com.mudassir.memory.ml.Resampler
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Decodes audio files into the editor's PCM, and encodes edited audio back to .m4a. */
object AudioCodec {
    private const val TAG = "AudioCodec"
    private const val BATCH = 32

    /** Copies [uri] to [scratch] (a local file reads more predictably than a content provider), then decodes it. */
    fun decode(
        context: Context,
        uri: Uri,
        scratch: File,
        newWriter: () -> PcmWriter,
        progress: (Float) -> Unit = {},
        cancelled: () -> Boolean = { false },
    ): PcmSource {
        try {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Can't open the clip")
            input.use { stream -> scratch.outputStream().use { stream.copyTo(it, 1 shl 16) } }
            return decode(scratch, newWriter, progress, cancelled)
        } finally {
            scratch.delete()
        }
    }

    /**
     * Any audio file Android can read, as mono at [EDIT_RATE]. AAC-LC (all of Memory's own audio) is
     * fed to the decoder 32 frames at a time as ADTS, which is about 20x faster than a frame at a time
     * (a minute of audio: 0.2 s instead of 5 s on a Galaxy A07). If a decoder gives back less audio
     * than that should produce, it's decoded again a frame at a time.
     */
    fun decode(file: File, newWriter: () -> PcmWriter, progress: (Float) -> Unit = {}, cancelled: () -> Boolean = { false }): PcmSource {
        val started = SystemClock.elapsedRealtime()
        val batched = newWriter()
        try {
            val frames = decodeAacBatched(file, batched, progress, cancelled)
            if (frames != null) {
                val expected = frames * AudioConfig.SAMPLES_PER_FRAME
                if (batched.length >= expected * 0.95) {
                    Log.i(TAG, "Decoded ${batched.length} samples in ${SystemClock.elapsedRealtime() - started} ms (batched)")
                    return batched.finish()
                }
                Log.w(TAG, "Batched decoding gave ${batched.length} of $expected samples; decoding frame by frame")
            }
        } catch (e: CancellationException) {
            batched.abandon()
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Batched decoding failed; decoding frame by frame", e)
        }
        batched.abandon()
        val writer = newWriter()
        try {
            decodeFramewise(file, writer, progress, cancelled)
            Log.i(TAG, "Decoded ${writer.length} samples in ${SystemClock.elapsedRealtime() - started} ms")
            return writer.finish()
        } catch (e: Throwable) {
            writer.abandon()
            throw e
        }
    }

    /** Returns the number of AAC frames fed, or null if the file isn't AAC-LC (then nothing is written). */
    private fun decodeAacBatched(file: File, writer: PcmWriter, progress: (Float) -> Unit, cancelled: () -> Boolean): Long? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
            } ?: return null
            val format = extractor.getTrackFormat(track)
            val config = format.getByteBuffer("csd-0") ?: return null
            if (config.remaining() < 1 || (config.get(config.position()).toInt() and 0xFF) shr 3 != 2) return null // not AAC-LC
            extractor.selectTrack(track)
            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            val output = PcmOutput(writer, rate, channels)

            val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec = decoder
            decoder.configure(
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
                    setInteger(MediaFormat.KEY_IS_ADTS, 1)
                    setByteBuffer("csd-0", ByteBuffer.wrap(Adts.audioSpecificConfig(rate, channels)))
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, BATCH * Adts.MAX_FRAME_SIZE)
                },
                null,
                null,
                0,
            )
            decoder.start()

            val sample = ByteBuffer.allocate(Adts.MAX_FRAME_SIZE)
            val header = ByteArray(Adts.HEADER_SIZE)
            val info = MediaCodec.BufferInfo()
            var frames = 0L
            var inputDone = false
            var pending = -1 // size of a frame read but not yet fitted into a buffer
            while (true) {
                if (cancelled()) throw CancellationException()
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(5_000)
                    if (index >= 0) {
                        val buffer = decoder.getInputBuffer(index)!!
                        buffer.clear()
                        var count = 0
                        val firstTime = extractor.sampleTime
                        while (count < BATCH) {
                            val size = if (pending >= 0) pending else extractor.readSampleData(sample, 0)
                            pending = -1
                            if (size < 0) {
                                inputDone = true
                                break
                            }
                            if (buffer.remaining() < size + Adts.HEADER_SIZE) {
                                pending = size // starts the next buffer
                                break
                            }
                            Adts.writeHeader(header, size, rate, channels)
                            buffer.put(header)
                            sample.limit(size).position(0)
                            buffer.put(sample)
                            sample.clear()
                            extractor.advance()
                            count++
                        }
                        frames += count
                        if (durationUs > 0 && firstTime >= 0) progress((firstTime.toFloat() / durationUs).coerceIn(0f, 1f))
                        val flags = if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                        decoder.queueInputBuffer(index, 0, buffer.position(), maxOf(firstTime, 0L), flags)
                    }
                }
                val index = decoder.dequeueOutputBuffer(info, 5_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    output.formatChanged(decoder.outputFormat)
                } else if (index >= 0) {
                    val buffer = decoder.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        output.write(buffer.order(ByteOrder.nativeOrder()))
                    }
                    decoder.releaseOutputBuffer(index, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
            progress(1f)
            return if (rate == EDIT_RATE) frames else frames * EDIT_RATE / rate
        } finally {
            codec?.let {
                runCatching { it.stop() }
                it.release()
            }
            extractor.release()
        }
    }

    /**
     * One frame per buffer, for anything that isn't AAC-LC. The codec runs in asynchronous mode: it
     * calls back as buffers become free instead of being polled.
     */
    private fun decodeFramewise(file: File, writer: PcmWriter, progress: (Float) -> Unit, cancelled: () -> Boolean) {
        val extractor = MediaExtractor()
        val thread = HandlerThread("decoder").apply { start() }
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("No audio in this file")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            val output = PcmOutput(writer, format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))

            val done = CountDownLatch(1)
            var failure: Throwable? = null
            var inputDone = false
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = decoder
            decoder.setCallback(
                object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
                        if (inputDone || done.count == 0L) return
                        try {
                            val size = extractor.readSampleData(mc.getInputBuffer(index)!!, 0)
                            if (size < 0 || cancelled()) {
                                mc.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val time = extractor.sampleTime
                                mc.queueInputBuffer(index, 0, size, time, 0)
                                if (durationUs > 0) progress((time.toFloat() / durationUs).coerceIn(0f, 1f))
                                extractor.advance()
                            }
                        } catch (e: Exception) {
                            failure = e
                            done.countDown()
                        }
                    }

                    override fun onOutputBufferAvailable(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                        if (done.count == 0L) return
                        try {
                            val buffer = mc.getOutputBuffer(index)
                            if (buffer != null && info.size > 0) {
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                output.write(buffer.order(ByteOrder.nativeOrder()))
                            }
                            mc.releaseOutputBuffer(index, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) done.countDown()
                        } catch (e: Exception) {
                            failure = e
                            done.countDown()
                        }
                    }

                    override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) = output.formatChanged(format)

                    override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                        failure = e
                        done.countDown()
                    }
                },
                Handler(thread.looper),
            )
            decoder.configure(format, null, null, 0)
            decoder.start()
            while (!done.await(100, TimeUnit.MILLISECONDS)) {
                if (cancelled()) break
            }
            if (cancelled()) throw CancellationException()
            failure?.let { throw it }
            progress(1f)
        } finally {
            codec?.let {
                runCatching { it.stop() }
                it.release()
            }
            thread.quitSafely()
            extractor.release()
        }
    }

    /** Turns decoder output (16-bit or float, any channels, any rate) into mono at [EDIT_RATE]. */
    private class PcmOutput(private val writer: PcmWriter, private var rate: Int, private var channels: Int) {
        private var floatPcm = false
        private var resampler = if (rate != EDIT_RATE) Resampler(rate, EDIT_RATE) else null
        private var mono = ShortArray(0)
        private var monoFloat = FloatArray(0)

        fun formatChanged(format: MediaFormat) {
            rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            floatPcm = format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            resampler = if (rate != EDIT_RATE) Resampler(rate, EDIT_RATE) else null
        }

        fun write(buffer: ByteBuffer) {
            val frames = buffer.remaining() / ((if (floatPcm) 4 else 2) * channels)
            if (monoFloat.size < frames) monoFloat = FloatArray(frames)
            if (floatPcm) {
                val f = buffer.asFloatBuffer()
                for (i in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until channels) sum += f.get(i * channels + c)
                    monoFloat[i] = sum / channels
                }
            } else {
                val s = buffer.asShortBuffer()
                if (channels == 1 && resampler == null) {
                    // The usual case (Memory's own clips): straight through.
                    if (mono.size < frames) mono = ShortArray(frames)
                    s.get(mono, 0, frames)
                    writer.write(mono, 0, frames)
                    return
                }
                for (i in 0 until frames) {
                    var sum = 0
                    for (c in 0 until channels) sum += s.get(i * channels + c)
                    monoFloat[i] = sum / (channels * 32768f)
                }
            }
            val r = resampler
            if (r != null) {
                val out = r.process(monoFloat, frames)
                writer.write(out, out.size)
            } else {
                if (mono.size < frames) mono = ShortArray(frames)
                for (i in 0 until frames) mono[i] = PcmWriter.toShort(monoFloat[i])
                writer.write(mono, 0, frames)
            }
        }
    }

    /** Encodes [doc] as AAC-LC in an .m4a file, like the recorder's clips. Returns the duration in ms. */
    fun encodeM4a(doc: AudioDoc, out: File, progress: (Float) -> Unit = {}, cancelled: () -> Boolean = { false }): Long {
        val encoder = AacEncoder(EDIT_RATE, 1, AudioConfig.BIT_RATE)
        try {
            M4aWriter(out, EDIT_RATE, 1).use { writer ->
                val sink: (ByteArray, Int) -> Unit = { frame, length -> writer.write(frame, length, Adts.HEADER_SIZE) }
                val chunk = ShortArray(8192)
                var position = 0L
                while (position < doc.length) {
                    if (cancelled()) throw CancellationException()
                    val n = doc.read(position, chunk, 0, chunk.size)
                    if (n <= 0) break
                    encoder.encode(chunk, n, sink)
                    position += n
                    progress(position.toFloat() / doc.length)
                }
                encoder.finish(sink)
            }
        } finally {
            encoder.release()
        }
        return samplesToMs(doc.length)
    }
}
