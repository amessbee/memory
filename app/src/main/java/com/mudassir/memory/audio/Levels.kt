package com.mudassir.memory.audio

import kotlin.math.log10
import kotlin.math.roundToInt

object Levels {
    /** Maps a peak 16-bit sample amplitude to 0..255 on a 60 dB log scale (how loud it sounds). */
    fun fromPeak(peak: Int): Int {
        if (peak <= 0) return 0
        val db = 20 * log10(peak / 32767.0)
        return (((db + 60) / 60).coerceIn(0.0, 1.0) * 255).roundToInt()
    }
}
