package com.mudassir.memory.edit

import com.mudassir.memory.audio.AudioConfig
import com.mudassir.memory.audio.Levels
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.roundToInt

/** The editor works on 16-bit mono PCM at the recorder's rate. */
const val EDIT_RATE = AudioConfig.SAMPLE_RATE

/** Samples per loudness value, as in the recorder's `.lvl` files. */
const val LEVEL_BLOCK = AudioConfig.SAMPLES_PER_FRAME

fun msToSamples(ms: Long): Long = ms * EDIT_RATE / 1000
fun samplesToMs(samples: Long): Long = samples * 1000 / EDIT_RATE

/**
 * Decoded or rendered audio in a scratch file, never changed once written: edits only point into it
 * ([Piece]). Read through a memory map, so even an hour of audio doesn't sit in the app's memory.
 */
class PcmSource internal constructor(val file: File, val length: Long, val levels: ByteArray) {
    private val samples: ShortBuffer = RandomAccessFile(file, "r").use { raf ->
        raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, length * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    }

    /** Copies [count] samples starting at [start]. Safe to call from several threads. */
    fun read(start: Long, dst: ShortArray, offset: Int, count: Int) {
        val view = samples.duplicate()
        view.position(start.toInt())
        view.get(dst, offset, count)
    }
}

/** Writes a new [PcmSource], working out its loudness values on the way. */
class PcmWriter(private val file: File) {
    private val out = BufferedOutputStream(FileOutputStream(file), 1 shl 16)
    private val bytes = ByteArray(8192)
    private var levels = ByteArray(1024)
    private var levelCount = 0
    private var blockPeak = 0
    private var blockFill = 0
    private var shorts = ShortArray(0)

    var length = 0L
        private set

    fun write(pcm: ShortArray, offset: Int, count: Int) {
        var i = 0
        while (i < count) {
            val n = minOf(bytes.size / 2, count - i)
            for (k in 0 until n) {
                val v = pcm[offset + i + k].toInt()
                bytes[2 * k] = v.toByte()
                bytes[2 * k + 1] = (v shr 8).toByte()
                val a = abs(v)
                if (a > blockPeak) blockPeak = a
                if (++blockFill == LEVEL_BLOCK) endBlock()
            }
            out.write(bytes, 0, 2 * n)
            i += n
        }
        length += count
    }

    /** Floats in -1..1; anything beyond is clipped. */
    fun write(samples: FloatArray, count: Int) {
        if (shorts.size < count) shorts = ShortArray(count)
        for (k in 0 until count) shorts[k] = toShort(samples[k])
        write(shorts, 0, count)
    }

    fun writeSilence(count: Long) {
        val zeros = ShortArray(4096)
        var left = count
        while (left > 0) {
            val n = minOf(left, zeros.size.toLong()).toInt()
            write(zeros, 0, n)
            left -= n
        }
    }

    private fun endBlock() {
        if (levelCount == levels.size) levels = levels.copyOf(levels.size * 2)
        levels[levelCount++] = Levels.fromPeak(blockPeak).toByte()
        blockPeak = 0
        blockFill = 0
    }

    fun finish(): PcmSource {
        if (blockFill > 0) endBlock()
        out.close()
        return PcmSource(file, length, levels.copyOf(levelCount))
    }

    /** Gives up and deletes the file. */
    fun abandon() {
        runCatching { out.close() }
        file.delete()
    }

    companion object {
        fun toShort(v: Float): Short = (v * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
    }
}
