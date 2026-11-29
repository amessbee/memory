package com.mudassir.memory.audio

/** What a waveform view needs, in milliseconds (wall-clock for recordings, from 0 in the editor). */
interface WaveData {
    /** Loudness 0..1 per bucket of [fromMs, toMs); -1 where there's no audio. */
    fun peaks(fromMs: Long, toMs: Long, buckets: Int): FloatArray

    /** [com.mudassir.memory.ml.SpeakerLabels] value per bucket (all NONE when unknown). */
    fun labels(fromMs: Long, toMs: Long, buckets: Int): ByteArray

    /** Stretches with nothing recorded, to mark as such. */
    fun gaps(fromMs: Long, toMs: Long): List<LongRange>
}
