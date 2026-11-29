package com.mudassir.memory.edit

import com.mudassir.memory.ml.Resampler
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sign
import kotlin.math.sqrt
import kotlin.math.tanh

/** Receives processed samples (floats in -1..1). */
fun interface SampleSink {
    fun write(samples: FloatArray, count: Int)
}

/**
 * Turns a stretch of audio into new audio, a chunk at a time, so any length can be processed in
 * little memory. Effects that need to know the whole input first (its peak, its quietest parts)
 * see it [analysisPasses] times through [analyze] before [process].
 */
abstract class Effect {
    open val analysisPasses: Int get() = 0
    open fun analyze(pass: Int, input: FloatArray, count: Int) {}
    open fun endAnalysis(pass: Int) {}

    /** Called once before [process], with the input's length in samples. */
    open fun start(inputLength: Long) {}
    abstract fun process(input: FloatArray, count: Int, out: SampleSink)
    open fun finish(out: SampleSink) {}
}

/** Keeps peaks from clipping harshly: unchanged up to 0.89, then curves smoothly towards 1. */
internal fun softClip(x: Float): Float {
    val a = abs(x)
    if (a <= KNEE) return x
    return sign(x) * (KNEE + (1f - KNEE) * tanh((a - KNEE) / (1f - KNEE)))
}

private const val KNEE = 0.89f

fun dbToGain(db: Double): Float = 10.0.pow(db / 20).toFloat()

/** Louder or quieter by [db] decibels. */
class Gain(private val db: Double) : Effect() {
    private val factor = dbToGain(db)
    private var buf = FloatArray(0)

    override fun process(input: FloatArray, count: Int, out: SampleSink) {
        if (buf.size < count) buf = FloatArray(count)
        for (i in 0 until count) buf[i] = softClip(input[i] * factor)
        out.write(buf, count)
    }
}

/** Scales so the loudest peak is at [targetDb] (dBFS). */
class Normalize(private val targetDb: Double = -1.0) : Effect() {
    private var peak = 0f
    private var factor = 1f
    private var buf = FloatArray(0)

    override val analysisPasses get() = 1
    override fun analyze(pass: Int, input: FloatArray, count: Int) {
        for (i in 0 until count) peak = max(peak, abs(input[i]))
    }

    override fun start(inputLength: Long) {
        factor = if (peak > 1e-4f) dbToGain(targetDb) / peak else 1f
    }

    override fun process(input: FloatArray, count: Int, out: SampleSink) {
        if (buf.size < count) buf = FloatArray(count)
        for (i in 0 until count) buf[i] = (input[i] * factor).coerceIn(-1f, 1f)
        out.write(buf, count)
    }
}

/**
 * Evens out loudness so quiet speech comes up and loud bits don't dominate: a compressor (fast
 * attack, slower release), then the result is raised until its peak is at -1 dBFS.
 */
class Loudness(strong: Boolean) : Effect() {
    private val thresholdDb = if (strong) -34.0 else -26.0
    private val ratio = if (strong) 4.0 else 2.5
    private val attack = exp(-1.0 / (0.005 * EDIT_RATE))
    private val release = exp(-1.0 / (0.25 * EDIT_RATE))
    private var env = 0.0
    private var outPeak = 0f
    private var makeup = 1f
    private var buf = FloatArray(0)

    private fun compress(x: Float): Float {
        val a = abs(x).toDouble()
        env = if (a > env) attack * env + (1 - attack) * a else release * env + (1 - release) * a
        val levelDb = 20 * log10(env + 1e-9)
        val gainDb = if (levelDb > thresholdDb) (thresholdDb + (levelDb - thresholdDb) / ratio) - levelDb else 0.0
        return (x * 10.0.pow(gainDb / 20)).toFloat()
    }

    override val analysisPasses get() = 1
    override fun analyze(pass: Int, input: FloatArray, count: Int) {
        for (i in 0 until count) outPeak = max(outPeak, abs(compress(input[i])))
    }

    override fun start(inputLength: Long) {
        env = 0.0
        makeup = if (outPeak > 1e-4f) dbToGain(-1.0) / outPeak else 1f
    }

    override fun process(input: FloatArray, count: Int, out: SampleSink) {
        if (buf.size < count) buf = FloatArray(count)
        for (i in 0 until count) buf[i] = softClip(compress(input[i]) * makeup)
        out.write(buf, count)
    }
}

/** Fades in from silence (or out to silence) across the whole input, on a smooth S-curve. */
class Fade(private val fadeIn: Boolean) : Effect() {
    private var length = 1L
    private var position = 0L
    private var buf = FloatArray(0)

    override fun start(inputLength: Long) {
        length = inputLength.coerceAtLeast(1)
        position = 0
    }

    override fun process(input: FloatArray, count: Int, out: SampleSink) {
        if (buf.size < count) buf = FloatArray(count)
        for (i in 0 until count) {
            val t = (position++).toDouble() / length
            val g = (1 - cos(PI * t)) / 2
            buf[i] = input[i] * (if (fadeIn) g else 1 - g).toFloat()
        }
        out.write(buf, count)
    }
}

/** Silence of the same length. */
class Silence : Effect() {
    private var buf = FloatArray(0)
    override fun process(input: FloatArray, count: Int, out: SampleSink) {
        if (buf.size < count) buf = FloatArray(count)
        buf.fill(0f, 0, count)
        out.write(buf, count)
    }
}

/** Faster or slower by [factor] (2 = twice as fast), keeping the pitch. */
class Speed(private val factor: Double) : Effect() {
    private val stretch = Wsola(1.0 / factor)
    override fun start(inputLength: Long) = stretch.start(inputLength)
    override fun process(input: FloatArray, count: Int, out: SampleSink) = stretch.process(input, count, out)
    override fun finish(out: SampleSink) = stretch.finish(out)
}

/** Higher or lower by [semitones], keeping the length: stretch by the pitch ratio, then resample back. */
class Pitch(semitones: Double) : Effect() {
    private val ratio = 2.0.pow(semitones / 12)
    private val stretch = Wsola(ratio)

    // Rational approximation of the ratio for the resampler: within half a cent.
    private val resampler = Resampler((ratio * 1000).roundToInt(), 1000)
    private var inputLength = 0L
    private var written = 0L
    private val toResampler = SampleSink { samples, count -> emit(resampler.process(samples, count)) }
    private var sink: SampleSink? = null

    private fun emit(samples: FloatArray) {
        val n = minOf(samples.size.toLong(), inputLength - written).toInt()
        if (n > 0) {
            sink?.write(samples, n)
            written += n
        }
    }

    override fun start(inputLength: Long) {
        this.inputLength = inputLength
        written = 0
        stretch.start(inputLength)
    }

    override fun process(input: FloatArray, count: Int, out: SampleSink) {
        sink = out
        stretch.process(input, count, toResampler)
    }

    override fun finish(out: SampleSink) {
        sink = out
        stretch.finish(toResampler)
        emit(resampler.process(FloatArray(64), 64)) // push the resampler's last samples through
        if (written < inputLength) {
            val pad = FloatArray((inputLength - written).toInt())
            out.write(pad, pad.size)
            written = inputLength
        }
    }
}

/**
 * Time-stretching by waveform-similarity overlap-add (WSOLA): overlapping 23 ms windows are taken
 * from the input at a different rate than they are laid down, each shifted by up to 6 ms to the
 * spot that best continues the previous one, so voices stay natural. [stretch] = output length /
 * input length.
 */
class Wsola(private val stretch: Double) {
    private val n = 1024
    private val hop = n / 2 // synthesis hop
    private val analysisHop = hop / stretch
    private val tolerance = 256
    private val window = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / n)).toFloat() } // periodic Hann: sums to 1 at 50%

    private var buf = FloatArray(1 shl 15)
    private var bufStart = 0L // absolute (padded) input index of buf[0]
    private var bufLen = 0
    private var frame = 0L
    private var previous = 0L
    private val acc = FloatArray(n)
    private val chunk = FloatArray(hop)
    private var target = 0L
    private var emitted = 0L
    private var dropped = 0

    fun start(inputLength: Long) {
        target = (inputLength * stretch).roundToLong()
        // Half a window of silence in front, so the first frame doesn't fade the start in.
        append(FloatArray(hop), hop)
    }

    private fun append(input: FloatArray, count: Int) {
        if (bufLen + count > buf.size) {
            // Drop what no future frame can use before growing.
            val keepFrom = minOf(nominal(frame) - tolerance, previous + hop).coerceAtLeast(bufStart)
            val drop = (keepFrom - bufStart).toInt().coerceIn(0, bufLen)
            System.arraycopy(buf, drop, buf, 0, bufLen - drop)
            bufLen -= drop
            bufStart += drop
            if (bufLen + count > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, bufLen + count))
        }
        System.arraycopy(input, 0, buf, bufLen, count)
        bufLen += count
    }

    private fun nominal(k: Long): Long = (k * analysisHop).roundToLong()
    private fun at(abs: Long): Float = buf[(abs - bufStart).toInt()]

    private fun ready(): Boolean {
        val end = bufStart + bufLen
        return nominal(frame) + tolerance + n <= end && previous + hop + n <= end
    }

    private fun produce(out: SampleSink) {
        val position = if (frame == 0L) 0L else bestMatch()
        for (i in 0 until n) acc[i] += window[i] * at(position + i)
        previous = position
        frame++
        // The first half window is fully finished.
        var from = 0
        if (dropped < hop) {
            from = hop - dropped
            dropped = hop
        }
        val count = (hop - from).coerceAtMost((target - emitted).coerceAtLeast(0).toInt())
        if (count > 0) {
            System.arraycopy(acc, from, chunk, 0, count)
            out.write(chunk, count)
            emitted += count
        }
        System.arraycopy(acc, hop, acc, 0, n - hop)
        acc.fill(0f, n - hop, n)
    }

    /** The start near the nominal position whose first half best matches what naturally follows the previous frame. */
    private fun bestMatch(): Long {
        val template = previous + hop
        val centre = nominal(frame)
        var best = centre
        var bestScore = Double.NEGATIVE_INFINITY
        val length = n / 2
        for (delta in -tolerance..tolerance step 2) {
            val c = centre + delta
            if (c < bufStart) continue
            var dot = 0.0
            var energy = 1e-9
            var i = 0
            while (i < length) {
                val x = at(c + i)
                dot += x * at(template + i)
                energy += x * x
                i += 4
            }
            val score = dot / sqrt(energy)
            if (score > bestScore) {
                bestScore = score
                best = c
            }
        }
        return best
    }

    fun process(input: FloatArray, count: Int, out: SampleSink) {
        append(input, count)
        while (ready() && emitted < target) produce(out)
    }

    fun finish(out: SampleSink) {
        val pad = FloatArray(n + 2 * tolerance + hop)
        append(pad, pad.size)
        while (emitted < target) {
            if (!ready()) append(pad, pad.size)
            produce(out)
        }
    }
}

/**
 * Lowers steady background noise (hiss, hum, fans): learns the noise from the quietest 15% of the
 * input, then turns each frequency down as far as it is close to that noise. [strength] 0..2.
 */
class NoiseReduction(strength: Int) : Effect() {
    private val size = 1024
    private val hop = size / 4
    private val oversubtract = floatArrayOf(1.5f, 2.0f, 2.6f)[strength.coerceIn(0, 2)]
    private val floor = floatArrayOf(0.25f, 0.12f, 0.06f)[strength.coerceIn(0, 2)]
    private val fft = Fft(size)
    private val window = FloatArray(size) { (0.5 - 0.5 * cos(2 * PI * it / size)).toFloat() }
    private val bins = size / 2 + 1

    private var energies = FloatArray(1024)
    private var frames = 0
    private var quietLevel = 0f
    private val noise = FloatArray(bins)
    private var noiseFrames = 0

    private val re = FloatArray(size)
    private val im = FloatArray(size)
    private val gain = FloatArray(bins)
    private val previousGain = FloatArray(bins) { 1f }
    private val framer = Framer(size, hop)
    private val acc = FloatArray(size)
    private val outChunk = FloatArray(hop)
    private var inputLength = 0L
    private var emitted = 0L
    private var skip = size - hop

    override val analysisPasses get() = 2

    override fun analyze(pass: Int, input: FloatArray, count: Int) {
        framer.push(input, count) { frame ->
            if (pass == 0) {
                var e = 0f
                for (i in 0 until size) {
                    val v = frame[i] * window[i]
                    e += v * v
                }
                if (frames == energies.size) energies = energies.copyOf(frames * 2)
                energies[frames++] = e
            } else {
                val index = frames++
                if (energies[index] <= quietLevel) {
                    spectrum(frame)
                    for (b in 0 until bins) noise[b] += sqrt(re[b] * re[b] + im[b] * im[b])
                    noiseFrames++
                }
            }
        }
    }

    override fun endAnalysis(pass: Int) {
        framer.reset()
        if (pass == 0) {
            val sorted = energies.copyOf(frames).also { it.sort() }
            quietLevel = if (sorted.isEmpty()) 0f else sorted[(sorted.size * 0.15).toInt().coerceAtMost(sorted.size - 1)]
            frames = 0
        } else if (noiseFrames > 0) {
            for (b in 0 until bins) noise[b] /= noiseFrames
        }
    }

    private fun spectrum(frame: FloatArray) {
        for (i in 0 until size) {
            re[i] = frame[i] * window[i]
            im[i] = 0f
        }
        fft.transform(re, im, inverse = false)
    }

    override fun start(inputLength: Long) {
        this.inputLength = inputLength
        emitted = 0
        skip = size - hop
        acc.fill(0f)
    }

    private fun processFrame(frame: FloatArray, out: SampleSink) {
        spectrum(frame)
        for (b in 0 until bins) {
            val mag = sqrt(re[b] * re[b] + im[b] * im[b])
            val g = (1f - oversubtract * noise[b] / (mag + 1e-9f)).coerceIn(floor, 1f)
            // Let gains fall back slowly, which avoids the twittering of plain spectral subtraction.
            gain[b] = max(g, previousGain[b] * 0.6f)
        }
        for (b in 0 until bins) {
            val smooth = (gain[maxOf(b - 1, 0)] + gain[b] + gain[minOf(b + 1, bins - 1)]) / 3f
            previousGain[b] = gain[b]
            re[b] *= smooth
            im[b] *= smooth
            if (b in 1 until size / 2) {
                re[size - b] *= smooth
                im[size - b] *= smooth
            }
        }
        fft.transform(re, im, inverse = true)
        // Hann analysis and synthesis at 75% overlap add up to 1.5.
        for (i in 0 until size) acc[i] += re[i] * window[i] / 1.5f
        var from = 0
        if (skip > 0) {
            from = minOf(skip, hop)
            skip -= from
        }
        val count = (hop - from).coerceAtMost((inputLength - emitted).coerceAtLeast(0).toInt())
        if (count > 0) {
            System.arraycopy(acc, from, outChunk, 0, count)
            out.write(outChunk, count)
            emitted += count
        }
        System.arraycopy(acc, hop, acc, 0, size - hop)
        acc.fill(0f, size - hop, size)
    }

    override fun process(input: FloatArray, count: Int, out: SampleSink) {
        if (noiseFrames == 0) return out.write(input, count) // nothing quiet to learn from
        framer.push(input, count) { processFrame(it, out) }
    }

    override fun finish(out: SampleSink) {
        if (noiseFrames == 0) return
        val zeros = FloatArray(hop)
        while (emitted < inputLength) framer.push(zeros, hop) { processFrame(it, out) }
    }
}

/** Cuts a stream into overlapping frames: [size] samples every [hop], starting with size - hop zeros. */
internal class Framer(private val size: Int, private val hop: Int) {
    private val frame = FloatArray(size)
    private var fill = size - hop

    fun reset() {
        frame.fill(0f)
        fill = size - hop
    }

    fun push(input: FloatArray, count: Int, onFrame: (FloatArray) -> Unit) {
        var i = 0
        while (i < count) {
            val n = minOf(size - fill, count - i)
            System.arraycopy(input, i, frame, fill, n)
            fill += n
            i += n
            if (fill == size) {
                onFrame(frame)
                System.arraycopy(frame, hop, frame, 0, size - hop)
                fill = size - hop
            }
        }
    }
}

/** In-place radix-2 complex FFT. */
internal class Fft(private val size: Int) {
    private val cos = FloatArray(size / 2) { cos(2 * PI * it / size).toFloat() }
    private val sin = FloatArray(size / 2) { kotlin.math.sin(2 * PI * it / size).toFloat() }
    private val bits = Integer.numberOfTrailingZeros(size)

    init {
        require(size > 1 && size and (size - 1) == 0) { "FFT size must be a power of two" }
    }

    fun transform(re: FloatArray, im: FloatArray, inverse: Boolean) {
        for (i in 0 until size) {
            val j = Integer.reverse(i) ushr (32 - bits)
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= size) {
            val step = size / len
            for (start in 0 until size step len) {
                for (k in 0 until len / 2) {
                    val wr = cos[k * step]
                    val wi = if (inverse) sin[k * step] else -sin[k * step]
                    val a = start + k
                    val b = a + len / 2
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                }
            }
            len *= 2
        }
        if (inverse) {
            for (i in 0 until size) {
                re[i] /= size
                im[i] /= size
            }
        }
    }
}
