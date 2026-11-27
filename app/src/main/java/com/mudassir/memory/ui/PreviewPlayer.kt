package com.mudassir.memory.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mudassir.memory.data.ClipExporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Plays a slice of the rolling buffer. The slice is copied to a small temp file first (a byte copy
 * of AAC frames, a few milliseconds), which also makes the on-screen playhead exact.
 */
class PreviewPlayer(
    private val context: Context,
    private val exporter: ClipExporter,
    private val scope: CoroutineScope,
) {
    /** Wall-clock time currently being heard, or null when idle. */
    var positionMs by mutableStateOf<Long?>(null)
        private set

    /** True from the tap until playback ends (including the short preparation). */
    var active by mutableStateOf(false)
        private set

    private var job: Job? = null
    private var player: MediaPlayer? = null
    private var file: File? = null
    private var counter = 0

    fun play(fromMs: Long, toMs: Long) {
        stop()
        if (toMs <= fromMs) return
        active = true
        val target = File(context.cacheDir, "preview-${counter++}.aac")
        file = target
        job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { exporter.writeAdts(fromMs, toMs, target) }
                if (result.frames == 0) {
                    stop()
                    return@launch
                }
                val mp = MediaPlayer()
                player = mp
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                mp.setDataSource(target.path)
                mp.prepare()
                mp.setOnCompletionListener { stop() }
                mp.start()
                val base = result.firstFrameMs
                while (isActive) {
                    positionMs = base + mp.currentPosition
                    delay(30)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("PreviewPlayer", "Playback failed", e)
                stop()
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        player?.let {
            runCatching { it.stop() }
            it.release()
        }
        player = null
        file?.delete()
        file = null
        positionMs = null
        active = false
    }
}
