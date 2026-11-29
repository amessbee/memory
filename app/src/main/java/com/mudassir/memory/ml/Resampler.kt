package com.mudassir.memory.ml

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Streaming windowed-sinc resampler (e.g. 44.1 kHz recording to the 16 kHz the speech models use, or
 * the editor's pitch shifting). Low-passes at 90% of the lower Nyquist frequency so higher sounds
 * don't fold into the voice band.
 *
 * The rates are in a fixed ratio (44100:16000 = 441:160), so output samples fall on only `160`
 * different fractional positions; the filter for each is computed once.
 */
class Resampler(inRate: Int, outRate: Int, private val halfTaps: Int = 16) {
    private val up: Int
    private val down: Int

    init {
        val g = gcd(inRate, outRate)
        up = outRate / g
        down = inRate / g
    }

    /** taps[phase][t] weights input sample (base + t - halfTaps + 1) for an output at base + phase/up. */
    private val taps: Array<FloatArray> = run {
        // 90% of whichever Nyquist frequency is lower: the output's when downsampling, the input's when upsampling.
        val cutoff = 0.9 * minOf(1.0, outRate.toDouble() / inRate)
        Array(up) { phase ->
            val frac = phase.toDouble() / up
            FloatArray(2 * halfTaps) { t ->
                val d = (t - halfTaps + 1) - frac
                val x = cutoff * d
                val sinc = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)
                val window = 0.5 + 0.5 * cos(PI * d / halfTaps)
                (cutoff * sinc * window).toFloat()
            }
        }
    }

    private var buf = FloatArray(8192)
    private var bufLen = 0
    private var bufStart = 0L // absolute input index of buf[0]
    private var outIndex = 0L // absolute index of the next output sample

    fun reset() {
        bufLen = 0
        bufStart = 0L
        outIndex = 0L
    }

    /** Feeds [n] samples and returns the output samples that are now complete. */
    fun process(input: FloatArray, n: Int = input.size): FloatArray {
        if (bufLen + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, bufLen + n))
        System.arraycopy(input, 0, buf, bufLen, n)
        bufLen += n
        val end = bufStart + bufLen

        val out = FloatArray(((end * up) / down - outIndex).toInt().coerceAtLeast(0) + 1)
        var count = 0
        while (true) {
            val num = outIndex * down
            val base = num / up
            if (base + halfTaps >= end) break // its filter window hasn't fully arrived
            val kernel = taps[(num % up).toInt()]
            val first = base - halfTaps + 1 - bufStart
            var sum = 0f
            for (t in kernel.indices) {
                val i = (first + t).toInt()
                if (i >= 0) sum += buf[i] * kernel[t]
            }
            out[count++] = sum
            outIndex++
        }
        // Keep only what the next output still needs.
        val keepFrom = (outIndex * down) / up - halfTaps
        if (keepFrom > bufStart) {
            val drop = (keepFrom - bufStart).toInt().coerceAtMost(bufLen)
            System.arraycopy(buf, drop, buf, 0, bufLen - drop)
            bufLen -= drop
            bufStart += drop
        }
        return out.copyOf(count)
    }

    private companion object {
        tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
    }
}
