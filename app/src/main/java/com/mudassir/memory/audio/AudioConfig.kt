package com.mudassir.memory.audio

/** Fixed recording format. AAC-LC mono at 96 kbps is ~43 MB per hour, so the rolling buffer stays small. */
object AudioConfig {
    const val SAMPLE_RATE = 44_100
    const val CHANNELS = 1
    const val BIT_RATE = 96_000

    /** Every AAC-LC frame holds 1024 PCM samples. We also store one level byte per 1024 samples. */
    const val SAMPLES_PER_FRAME = 1024

    fun frameDurationMs(sampleRate: Int): Double = SAMPLES_PER_FRAME * 1000.0 / sampleRate
}
