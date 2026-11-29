package com.mudassir.memory.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer

/** Puts ADTS-framed AAC into an MP4 container (.m4a), which every phone, chat app and computer plays. */
class M4aWriter(file: File, private val sampleRate: Int, channels: Int) : Closeable {
    private val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val track: Int
    private val sample = ByteBuffer.allocateDirect(Adts.MAX_FRAME_SIZE)
    private val info = MediaCodec.BufferInfo()
    private var started = false

    var frames = 0L
        private set

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(Adts.audioSpecificConfig(sampleRate, channels)))
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AudioConfig.BIT_RATE)
        }
        try {
            track = muxer.addTrack(format)
            muxer.start()
            started = true
        } catch (e: Exception) {
            runCatching { muxer.release() }
            throw e
        }
    }

    fun write(frame: ByteArray, length: Int, headerSize: Int) {
        sample.clear()
        sample.put(frame, headerSize, length - headerSize)
        sample.flip()
        val ptsUs = frames * AudioConfig.SAMPLES_PER_FRAME * 1_000_000L / sampleRate
        info.set(0, length - headerSize, ptsUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        muxer.writeSampleData(track, sample, info)
        frames++
    }

    override fun close() {
        if (started) runCatching { muxer.stop() }
        runCatching { muxer.release() }
    }
}
