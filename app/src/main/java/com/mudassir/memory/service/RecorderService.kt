package com.mudassir.memory.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.widget.Toast
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.mudassir.memory.audio.RecorderEngine
import com.mudassir.memory.data.ClipNames
import com.mudassir.memory.data.NothingRecordedException
import com.mudassir.memory.memoryApp
import com.mudassir.memory.ml.SpeakerStatus
import com.mudassir.memory.ml.SpeakerTagger
import com.mudassir.memory.ml.VoiceMemory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Foreground service that keeps the microphone recording into the rolling buffer. */
class RecorderService : Service() {
    private var engine: RecorderEngine? = null
    private var tagger: SpeakerTagger? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Speaker colours can pause while Battery Saver is on (a setting). */
    private val powerSaveReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = syncSpeakerTagger()
    }
    private var powerSaveRegistered = false

    private val engineListener = object : RecorderEngine.Listener {
        override fun onMicAvailable(available: Boolean) {
            RecorderStatus.state.update {
                it.copy(problem = if (available) null else "Microphone is busy (call or another recorder) — retrying…")
            }
        }

        override fun onLevel(level: Float) {
            RecorderStatus.level.value = level
        }

        override fun onStorageChanged() {
            checkStorage()
        }

        override fun onFatalError(message: String) {
            mainHandler.post {
                Log.e(TAG, "Recording stopped: $message")
                stopRecording()
                Notifications.showResumePrompt(this@RecorderService, "Recording stopped ($message). Tap to restart.")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRecording()
                return START_NOT_STICKY
            }
            ACTION_SAVE_LAST -> {
                saveLast(intent.getIntExtra(EXTRA_SECONDS, 60))
                return if (engine != null) START_STICKY else START_NOT_STICKY
            }
            ACTION_UPDATE_NOTIFICATION -> {
                if (engine != null) {
                    enterForeground()
                    syncSpeakerTagger()
                } else {
                    stopSelf()
                }
            }
            else -> {
                // ACTION_START, or a null intent when Android restarts us after killing the process.
                if (intent == null && !memoryApp.prefs.wantRecording) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startRecording()
            }
        }
        return START_STICKY
    }

    private fun startRecording() {
        if (engine != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopSelf()
            return
        }
        if (!enterForeground()) {
            Notifications.showResumePrompt(this)
            stopSelf()
            return
        }
        Notifications.cancelResumePrompt(this)
        acquireWakeLock()
        RecorderStatus.state.value = RecorderStatus.State(running = true, sinceMs = System.currentTimeMillis())
        val prefs = memoryApp.prefs
        engine = RecorderEngine(memoryApp.store, { prefs.blockMs }, engineListener).also { it.start() }
        if (!powerSaveRegistered) {
            ContextCompat.registerReceiver(
                this,
                powerSaveReceiver,
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            powerSaveRegistered = true
        }
        syncSpeakerTagger()
        checkStorage()
    }

    /** Starts or stops speaker colouring to match Settings (and Battery Saver, if chosen there). */
    private fun syncSpeakerTagger() {
        val prefs = memoryApp.prefs
        val running = engine
        val batterySaver = prefs.pauseColorsOnBatterySaver && getSystemService(PowerManager::class.java).isPowerSaveMode
        val wanted = running != null && prefs.speakerColors && !batterySaver
        if (running != null && wanted && tagger == null) {
            tagger = SpeakerTagger(assets, VoiceMemory.file(this)) { prefs.speakerSettings }.also {
                it.start()
                running.tap = it
            }
        } else if (!wanted && tagger != null) {
            running?.tap = null
            tagger?.stop()
            tagger = null
        }
        val paused = running != null && prefs.speakerColors && batterySaver
        SpeakerStatus.update { it.copy(pausedForBattery = paused) }
    }

    private fun unregisterPowerSave() {
        if (powerSaveRegistered) {
            unregisterReceiver(powerSaveReceiver)
            powerSaveRegistered = false
        }
    }

    private fun checkStorage() {
        val app = memoryApp
        app.scope.launch(Dispatchers.IO) {
            runCatching { StorageWatch.check(app) }.onFailure { Log.w(TAG, "Storage check failed", it) }
        }
    }

    /** Returns false when Android refuses (e.g. microphone service started from the background on 14+). */
    private fun enterForeground(): Boolean {
        val prefs = memoryApp.prefs
        val notification = Notifications.recording(this, prefs.showStatusIcon, prefs.blockMinutes)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceCompat.startForeground(this, Notifications.ID_RECORDING, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(Notifications.ID_RECORDING, notification)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not enter the foreground", e)
            false
        }
    }

    private fun stopRecording() {
        engine?.requestStop()
        engine = null
        unregisterPowerSave()
        syncSpeakerTagger()
        releaseWakeLock()
        RecorderStatus.state.value = RecorderStatus.State()
        RecorderStatus.level.value = 0f
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun saveLast(seconds: Int) {
        val app = memoryApp
        val now = System.currentTimeMillis()
        val from = now - seconds * 1000L
        app.scope.launch {
            val message = try {
                val clip = app.exporter.saveToLibrary(from, now, ClipNames.default(from))
                "Saved “${clip.name}”"
            } catch (_: NothingRecordedException) {
                "Nothing recorded in the last ${seconds / 60} min"
            } catch (e: Exception) {
                Log.e(TAG, "Quick save failed", e)
                "Couldn't save: ${e.message}"
            }
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
            if (engine == null) stopSelf()
        }
    }

    @SuppressLint("WakelockTimeout") // Held exactly as long as recording is on.
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Memory:recorder")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        engine?.requestStop()
        engine = null
        unregisterPowerSave()
        syncSpeakerTagger()
        releaseWakeLock()
        RecorderStatus.state.value = RecorderStatus.State()
        RecorderStatus.level.value = 0f
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RecorderService"
        private const val ACTION_START = "com.mudassir.memory.action.START"
        private const val ACTION_STOP = "com.mudassir.memory.action.STOP"
        private const val ACTION_SAVE_LAST = "com.mudassir.memory.action.SAVE_LAST"
        private const val ACTION_UPDATE_NOTIFICATION = "com.mudassir.memory.action.UPDATE_NOTIFICATION"
        private const val EXTRA_SECONDS = "seconds"

        /** Call only while the app is in the foreground (Android 14+ requirement for the microphone). */
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, intent(context, ACTION_START))
        }

        fun stop(context: Context) {
            context.startService(intent(context, ACTION_STOP))
        }

        fun saveLast(context: Context, seconds: Int) {
            context.startService(intent(context, ACTION_SAVE_LAST).putExtra(EXTRA_SECONDS, seconds))
        }

        fun refreshNotification(context: Context) {
            if (RecorderStatus.state.value.running) context.startService(intent(context, ACTION_UPDATE_NOTIFICATION))
        }

        fun savePendingIntent(context: Context, seconds: Int): PendingIntent = PendingIntent.getService(
            context,
            1000 + seconds,
            intent(context, ACTION_SAVE_LAST).putExtra(EXTRA_SECONDS, seconds),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private fun intent(context: Context, action: String) =
            Intent(context, RecorderService::class.java).setAction(action)
    }
}
