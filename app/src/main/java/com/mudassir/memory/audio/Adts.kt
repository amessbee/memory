package com.mudassir.memory.audio

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream

/**
 * Raw AAC framed with ADTS headers. Every frame carries its own header, so the files survive a crash
 * (nothing to finalise), can be cut at any frame, and can be joined by plain concatenation.
 */
object Adts {
    const val HEADER_SIZE = 7
    const val MAX_FRAME_SIZE = 8191

    private val SAMPLE_RATES = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
    )

    fun frequencyIndex(sampleRate: Int): Int {
        val index = SAMPLE_RATES.indexOf(sampleRate)
        require(index >= 0) { "Unsupported AAC sample rate: $sampleRate" }
        return index
    }

    /** Writes a 7-byte AAC-LC ADTS header (no CRC) for a frame with [payloadSize] bytes of AAC data. */
    fun writeHeader(dst: ByteArray, payloadSize: Int, sampleRate: Int, channels: Int) {
        val frameLength = payloadSize + HEADER_SIZE
        require(frameLength <= MAX_FRAME_SIZE) { "AAC frame too large: $frameLength" }
        val profile = 1 // AAC LC (audio object type 2), stored minus one
        val freq = frequencyIndex(sampleRate)
        dst[0] = 0xFF.toByte()
        dst[1] = 0xF1.toByte() // MPEG-4, layer 0, no CRC
        dst[2] = ((profile shl 6) or (freq shl 2) or (channels shr 2)).toByte()
        dst[3] = (((channels and 3) shl 6) or (frameLength shr 11)).toByte()
        dst[4] = ((frameLength shr 3) and 0xFF).toByte()
        dst[5] = (((frameLength and 7) shl 5) or 0x1F).toByte()
        dst[6] = 0xFC.toByte()
    }

    /** AudioSpecificConfig ("csd-0") for AAC-LC, needed when muxing frames into an .m4a file. */
    fun audioSpecificConfig(sampleRate: Int, channels: Int): ByteArray {
        val freq = frequencyIndex(sampleRate)
        return byteArrayOf(
            ((2 shl 3) or (freq shr 1)).toByte(),
            (((freq and 1) shl 7) or (channels shl 3)).toByte(),
        )
    }

    /** Total frame length (header included), or -1 if [b] does not start with an ADTS header. */
    fun frameLength(b: ByteArray): Int {
        if ((b[0].toInt() and 0xFF) != 0xFF || (b[1].toInt() and 0xF6) != 0xF0) return -1
        return ((b[3].toInt() and 0x03) shl 11) or
            ((b[4].toInt() and 0xFF) shl 3) or
            ((b[5].toInt() and 0xFF) ushr 5)
    }

    fun headerSize(b: ByteArray): Int = if ((b[1].toInt() and 0x01) == 1) 7 else 9
}

/** Sequentially reads whole ADTS frames from a file that may still be growing. */
class AdtsReader(file: File) : Closeable {
    private val input = BufferedInputStream(FileInputStream(file), 64 * 1024)

    /** Header size of the frame most recently returned by [next]. */
    var headerSize = Adts.HEADER_SIZE
        private set

    /**
     * Reads the next frame (header included) into [dst] and returns its length, or -1 at the end of
     * the data, on a partially written last frame, or on corruption.
     */
    fun next(dst: ByteArray): Int {
        if (!readFully(dst, 0, Adts.HEADER_SIZE)) return -1
        val length = Adts.frameLength(dst)
        if (length < Adts.HEADER_SIZE || length > dst.size) return -1
        headerSize = Adts.headerSize(dst)
        if (length <= headerSize) return -1
        if (!readFully(dst, Adts.HEADER_SIZE, length - Adts.HEADER_SIZE)) return -1
        return length
    }

    private fun readFully(b: ByteArray, offset: Int, length: Int): Boolean {
        var read = 0
        while (read < length) {
            val n = input.read(b, offset + read, length - read)
            if (n < 0) return false
            read += n
        }
        return true
    }

    override fun close() = input.close()
}
