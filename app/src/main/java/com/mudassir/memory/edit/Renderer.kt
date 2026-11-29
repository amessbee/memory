package com.mudassir.memory.edit

import java.util.concurrent.CancellationException

/** Runs effects over part of a document, writing the result as a new source. */
object Renderer {
    private const val CHUNK = 16_384

    /**
     * Renders [effect] over [from, to) of [doc] into [writer]. [progress] gets 0..1;
     * [cancelled] is checked between chunks and throws [CancellationException].
     */
    fun render(
        doc: AudioDoc,
        from: Long,
        to: Long,
        effect: Effect,
        writer: PcmWriter,
        progress: (Float) -> Unit = {},
        cancelled: () -> Boolean = { false },
    ) {
        val length = to - from
        val passes = effect.analysisPasses + 1
        val shorts = ShortArray(CHUNK)
        val floats = FloatArray(CHUNK)
        val sink = SampleSink { samples, count -> writer.write(samples, count) }

        fun sweep(pass: Int, onChunk: (FloatArray, Int) -> Unit) {
            var pos = from
            while (pos < to) {
                if (cancelled()) throw CancellationException()
                val n = doc.read(pos, shorts, 0, minOf(CHUNK.toLong(), to - pos).toInt())
                if (n <= 0) break
                for (i in 0 until n) floats[i] = shorts[i] / 32768f
                onChunk(floats, n)
                pos += n
                progress((pass + (pos - from).toFloat() / length) / passes)
            }
        }

        for (pass in 0 until effect.analysisPasses) {
            sweep(pass) { samples, n -> effect.analyze(pass, samples, n) }
            effect.endAnalysis(pass)
        }
        effect.start(length)
        sweep(passes - 1) { samples, n -> effect.process(samples, n, sink) }
        effect.finish(sink)
    }

    /** Writes [from, to) of [doc] backwards. */
    fun reverse(doc: AudioDoc, from: Long, to: Long, writer: PcmWriter, cancelled: () -> Boolean = { false }) {
        val shorts = ShortArray(CHUNK)
        var end = to
        while (end > from) {
            if (cancelled()) throw CancellationException()
            val n = minOf(CHUNK.toLong(), end - from).toInt()
            doc.read(end - n, shorts, 0, n)
            shorts.reverse(0, n)
            writer.write(shorts, 0, n)
            end -= n
        }
    }
}
