package com.mudassir.memory.edit

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Process
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Plays part of a document straight from the scratch files. The listening speed (0.5-2x) uses
 * Android's own time-stretching, so it changes nothing in the audio itself.
 */
class EditorPlayer(private val scope: CoroutineScope) {
    /** Sample being heard, or null when stopped. */
    var position by mutableStateOf<Long?>(null)
        private set

    var speed by mutableStateOf(1f)
        private set

    @Volatile private var track: AudioTrack? = null
    @Volatile private var stopRequested = false
    private var thread: Thread? = null
    private var ticker: Job? = null

    val playing: Boolean get() = position != null

    fun play(doc: AudioDoc, from: Long, to: Long, onFinished: (Long) -> Unit = {}) {
        stop()
        if (to <= from) return
        val minBuffer = AudioTrack.getMinBufferSize(EDIT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(EDIT_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minBuffer, EDIT_RATE / 4 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        applySpeed(t)
        track = t
        stopRequested = false
        position = from
        t.play()
        thread = Thread({ feed(t, doc, from, to) }, "editor-player").also { it.start() }
        ticker = scope.launch {
            while (isActive) {
                val current = track ?: break
                val head = runCatching { current.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
                val now = (from + head).coerceAtMost(to)
                position = now
                if (now >= to || thread?.isAlive != true) {
                    stop()
                    onFinished(now)
                    break
                }
                delay(30)
            }
        }
    }

    private fun feed(t: AudioTrack, doc: AudioDoc, from: Long, to: Long) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val chunk = ShortArray(4096)
        var pos = from
        try {
            while (!stopRequested && pos < to) {
                val n = doc.read(pos, chunk, 0, minOf(chunk.size.toLong(), to - pos).toInt())
                if (n <= 0) break
                var written = 0
                while (written < n && !stopRequested) {
                    val w = t.write(chunk, written, n - written)
                    if (w <= 0) break
                    written += w
                }
                pos += n
            }
            // Let the last of it play out.
            while (!stopRequested && (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL) < pos - from) Thread.sleep(10)
        } catch (e: Exception) {
            Log.w("EditorPlayer", "Playback stopped", e)
        } finally {
            runCatching { t.stop() }
            t.release()
        }
    }

    fun stop() {
        stopRequested = true
        ticker?.cancel()
        ticker = null
        track?.let { runCatching { it.pause(); it.flush() } }
        track = null
        thread = null
        position = null
    }

    fun changeSpeed(value: Float) {
        speed = value
        track?.let(::applySpeed)
    }

    private fun applySpeed(t: AudioTrack) {
        runCatching { t.playbackParams = PlaybackParams().setSpeed(speed).setPitch(1f) }
            .onFailure { Log.w("EditorPlayer", "Speed $speed not supported", it) }
    }
}
