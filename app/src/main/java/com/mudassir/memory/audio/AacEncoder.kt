package com.mudassir.memory.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.nio.ByteOrder
import kotlin.math.min

/** Streams 16-bit PCM through the platform AAC-LC encoder and emits ADTS-framed AAC frames. */
class AacEncoder(private val sampleRate: Int, private val channels: Int, bitRate: Int) {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val info = MediaCodec.BufferInfo()
    private val frame = ByteArray(Adts.MAX_FRAME_SIZE + 1)
    private var samplesQueued = 0L

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    /** Encodes [count] samples of [pcm]; [sink] receives (adtsFrame, length) for each finished frame. */
    fun encode(pcm: ShortArray, count: Int, sink: (ByteArray, Int) -> Unit) {
        var offset = 0
        while (offset < count) {
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val buffer = codec.getInputBuffer(index)
                if (buffer == null) {
                    codec.queueInputBuffer(index, 0, 0, presentationTimeUs(), 0)
                } else {
                    buffer.clear()
                    buffer.order(ByteOrder.nativeOrder())
                    val n = min(buffer.remaining() / 2, count - offset)
                    buffer.asShortBuffer().put(pcm, offset, n)
                    codec.queueInputBuffer(index, 0, n * 2, presentationTimeUs(), 0)
                    samplesQueued += n
                    offset += n
                }
            }
            drain(sink)
        }
    }

    private fun presentationTimeUs(): Long = samplesQueued * 1_000_000L / sampleRate

    private fun drain(sink: (ByteArray, Int) -> Unit) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index < 0) continue // output format / buffers changed
            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            if (!isConfig && info.size > 0 && info.size + Adts.HEADER_SIZE <= Adts.MAX_FRAME_SIZE) {
                val out = codec.getOutputBuffer(index)
                if (out != null) {
                    out.position(info.offset)
                    out.limit(info.offset + info.size)
                    Adts.writeHeader(frame, info.size, sampleRate, channels)
                    out.get(frame, Adts.HEADER_SIZE, info.size)
                    sink(frame, info.size + Adts.HEADER_SIZE)
                }
            }
            codec.releaseOutputBuffer(index, false)
        }
    }

    /** Encodes what's still buffered: call once after the last [encode]. */
    fun finish(sink: (ByteArray, Int) -> Unit) {
        var queued = false
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            if (!queued) {
                val index = codec.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    codec.queueInputBuffer(index, 0, 0, presentationTimeUs(), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    queued = true
                }
            }
            val index = codec.dequeueOutputBuffer(info, 10_000)
            if (index < 0) continue
            val end = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            if (!isConfig && info.size > 0 && info.size + Adts.HEADER_SIZE <= Adts.MAX_FRAME_SIZE) {
                codec.getOutputBuffer(index)?.let { out ->
                    out.position(info.offset)
                    out.limit(info.offset + info.size)
                    Adts.writeHeader(frame, info.size, sampleRate, channels)
                    out.get(frame, Adts.HEADER_SIZE, info.size)
                    sink(frame, info.size + Adts.HEADER_SIZE)
                }
            }
            codec.releaseOutputBuffer(index, false)
            if (end) return
        }
    }

    fun release() {
        runCatching { codec.stop() }
        codec.release()
    }
}
