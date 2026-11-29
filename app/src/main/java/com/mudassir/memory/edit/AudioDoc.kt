package com.mudassir.memory.edit

import com.mudassir.memory.audio.Levels
import kotlin.math.abs

/** [length] samples of [source], from [start]. */
class Piece(val source: PcmSource, val start: Long, val length: Long)

/**
 * The audio being edited: pieces of sources played one after another. Immutable; every edit makes
 * a new document, which is what makes undo cheap. Cutting, keeping, copying and pasting only
 * rearrange pieces; effects render new sources (see [Renderer]).
 */
class AudioDoc(pieces: List<Piece>) {
    val pieces: List<Piece> = pieces.filter { it.length > 0 }

    /** Where each piece starts in the document. */
    private val starts = LongArray(this.pieces.size + 1).also { s ->
        for (i in this.pieces.indices) s[i + 1] = s[i] + this.pieces[i].length
    }

    val length: Long get() = starts.last()
    val isEmpty: Boolean get() = length == 0L

    /** Index of the piece containing [position] (or the last one). */
    private fun pieceAt(position: Long): Int {
        var lo = 0
        var hi = pieces.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (starts[mid] <= position) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** Copies up to [count] samples from [position]; returns how many there were. */
    fun read(position: Long, dst: ShortArray, offset: Int, count: Int): Int {
        if (position >= length || count <= 0 || pieces.isEmpty()) return 0
        var p = pieceAt(position)
        var pos = position
        var done = 0
        while (done < count && p < pieces.size) {
            val piece = pieces[p]
            val within = pos - starts[p]
            val n = minOf((piece.length - within), (count - done).toLong()).toInt()
            if (n > 0) {
                piece.source.read(piece.start + within, dst, offset + done, n)
                done += n
                pos += n
            }
            p++
        }
        return done
    }

    /** The pieces covering [from, to). */
    fun slice(from: Long, to: Long): List<Piece> {
        val a = from.coerceIn(0, length)
        val b = to.coerceIn(a, length)
        if (a == b) return emptyList()
        val out = ArrayList<Piece>()
        for (i in pieces.indices) {
            val s = starts[i]
            val e = starts[i + 1]
            if (e <= a || s >= b) continue
            val cutStart = maxOf(a, s) - s
            val cutEnd = minOf(b, e) - s
            out += Piece(pieces[i].source, pieces[i].start + cutStart, cutEnd - cutStart)
        }
        return out
    }

    fun delete(from: Long, to: Long) = AudioDoc(slice(0, from) + slice(to, length))
    fun keep(from: Long, to: Long) = AudioDoc(slice(from, to))
    fun insert(at: Long, inserted: List<Piece>) = AudioDoc(slice(0, at) + inserted + slice(at, length))
    fun replace(from: Long, to: Long, with: List<Piece>) = AudioDoc(slice(0, from) + with + slice(to, length))

    /**
     * Loudness (0..1, same scale as the recorder's waveform) per bucket of [from, to). Uses the
     * sources' stored loudness when a bucket spans at least [LEVEL_BLOCK] samples, and the samples
     * themselves when zoomed in further. -1 beyond the end.
     */
    fun peaks(from: Long, to: Long, buckets: Int): FloatArray {
        val out = FloatArray(buckets.coerceAtLeast(0)) { -1f }
        if (buckets <= 0 || to <= from) return out
        val span = (to - from).toDouble() / buckets
        val scratch = ShortArray(LEVEL_BLOCK)
        for (b in 0 until buckets) {
            val s = from + (b * span).toLong()
            val e = maxOf(s + 1, from + ((b + 1) * span).toLong()).coerceAtMost(length)
            if (s >= length || s < 0) continue
            var peak = 0
            for (piece in slice(s, e)) {
                val end = piece.start + piece.length
                // Whole loudness blocks from the stored levels; the partial blocks at either edge from the samples.
                val firstBlock = (piece.start + LEVEL_BLOCK - 1) / LEVEL_BLOCK
                val endBlock = end / LEVEL_BLOCK
                if (endBlock > firstBlock) {
                    val levels = piece.source.levels
                    for (l in firstBlock.toInt() until minOf(endBlock, levels.size.toLong()).toInt()) {
                        peak = maxOf(peak, levels[l].toInt() and 0xFF)
                    }
                    peak = maxOf(peak, samplePeak(piece.source, piece.start, firstBlock * LEVEL_BLOCK, scratch))
                    peak = maxOf(peak, samplePeak(piece.source, endBlock * LEVEL_BLOCK, end, scratch))
                } else {
                    peak = maxOf(peak, samplePeak(piece.source, piece.start, end, scratch))
                }
            }
            out[b] = peak / 255f
        }
        return out
    }

    /** Loudness level (0..255) of the samples in [from, to) of [source]. */
    private fun samplePeak(source: PcmSource, from: Long, to: Long, scratch: ShortArray): Int {
        var max = 0
        var at = from
        while (at < to) {
            val n = minOf(to - at, scratch.size.toLong()).toInt()
            source.read(at, scratch, 0, n)
            for (k in 0 until n) max = maxOf(max, abs(scratch[k].toInt()))
            at += n
        }
        return if (to > from) Levels.fromPeak(max) else 0
    }

    companion object {
        val EMPTY = AudioDoc(emptyList())
    }
}
