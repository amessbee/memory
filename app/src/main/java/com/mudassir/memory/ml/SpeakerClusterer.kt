package com.mudassir.memory.ml

import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.math.sqrt

/**
 * Groups voiceprints (speaker embeddings) into speakers as they arrive. A voiceprint joins the most
 * similar known speaker if the cosine similarity reaches the threshold; otherwise it starts a new one.
 */
class SpeakerClusterer(private val maxSpeakers: Int = 64) {
    class Speaker(val id: Int, var centroid: FloatArray, var weight: Int, var lastHeardMs: Long)

    private val speakers = mutableListOf<Speaker>()
    private var nextId = 0

    val count: Int get() = speakers.size

    /** Returns the speaker id for [embedding]. Higher [threshold] = voices must match more closely. */
    fun assign(embedding: FloatArray, threshold: Float, nowMs: Long): Int {
        val e = Vectors.normalized(embedding)
        var best: Speaker? = null
        var bestSim = -2f
        for (s in speakers) {
            if (s.centroid.size != e.size) continue
            val sim = Vectors.dot(s.centroid, e)
            if (sim > bestSim) {
                bestSim = sim
                best = s
            }
        }
        if (best != null && bestSim >= threshold) {
            // Running mean, capped so a voice can drift slowly (colds, growing kids).
            val w = minOf(best.weight, MAX_WEIGHT).toFloat()
            best.centroid = Vectors.normalized(FloatArray(e.size) { best.centroid[it] * w + e[it] })
            best.weight++
            best.lastHeardMs = nowMs
            return best.id
        }
        if (speakers.size >= maxSpeakers) speakers.remove(speakers.minBy { it.lastHeardMs })
        val speaker = Speaker(nextId++, e, 1, nowMs)
        speakers += speaker
        return speaker.id
    }

    /** Forgets every known voice (ids keep counting up, so old colours aren't mixed up with new voices). */
    fun clear() = speakers.clear()

    fun save(out: DataOutputStream) {
        out.writeInt(VERSION)
        out.writeInt(nextId)
        out.writeInt(speakers.size)
        for (s in speakers) {
            out.writeInt(s.id)
            out.writeInt(s.weight)
            out.writeLong(s.lastHeardMs)
            out.writeInt(s.centroid.size)
            s.centroid.forEach(out::writeFloat)
        }
    }

    fun load(input: DataInputStream) {
        if (input.readInt() != VERSION) return
        speakers.clear()
        nextId = input.readInt()
        repeat(input.readInt()) {
            val id = input.readInt()
            val weight = input.readInt()
            val heard = input.readLong()
            val centroid = FloatArray(input.readInt()) { input.readFloat() }
            speakers += Speaker(id, centroid, weight, heard)
        }
    }

    private companion object {
        const val VERSION = 1
        const val MAX_WEIGHT = 50
    }
}

internal object Vectors {
    fun dot(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    fun normalized(v: FloatArray): FloatArray {
        val norm = sqrt(dot(v, v)).coerceAtLeast(1e-9f)
        return FloatArray(v.size) { v[it] / norm }
    }

    /** Cosine similarity. */
    fun similarity(a: FloatArray, b: FloatArray): Float =
        dot(a, b) / (sqrt(dot(a, a)) * sqrt(dot(b, b))).coerceAtLeast(1e-9f)
}

/**
 * Gives speakers colours, at most [SpeakerLabels.MAX_COLORS] (or fewer, as set) at a time. A
 * speaker keeps their colour while they're around; when a new voice needs one and all are taken,
 * it gets the colour that has gone unused the longest.
 */
class ColorSlots {
    private val owner = HashMap<Int, Int>() // slot -> speaker id
    private val lastUsed = HashMap<Int, Long>() // slot -> time

    fun slotFor(speakerId: Int, maxColors: Int, nowMs: Long): Int {
        val limit = maxColors.coerceIn(1, SpeakerLabels.MAX_COLORS)
        val current = owner.entries.firstOrNull { it.value == speakerId }?.key
        if (current != null && current < limit) {
            lastUsed[current] = nowMs
            return current
        }
        if (current != null) owner.remove(current) // beyond a newly lowered limit
        val slot = (0 until limit).firstOrNull { it !in owner } ?: (0 until limit).minBy { lastUsed[it] ?: Long.MIN_VALUE }
        owner[slot] = speakerId
        lastUsed[slot] = nowMs
        return slot
    }

    fun clear() {
        owner.clear()
        lastUsed.clear()
    }

    fun save(out: DataOutputStream) {
        out.writeInt(owner.size)
        for ((slot, speaker) in owner) {
            out.writeInt(slot)
            out.writeInt(speaker)
            out.writeLong(lastUsed[slot] ?: 0L)
        }
    }

    fun load(input: DataInputStream) {
        owner.clear()
        lastUsed.clear()
        repeat(input.readInt()) {
            val slot = input.readInt()
            owner[slot] = input.readInt()
            lastUsed[slot] = input.readLong()
        }
    }
}
