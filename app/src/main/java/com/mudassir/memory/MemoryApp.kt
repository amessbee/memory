package com.mudassir.memory

import android.app.Application
import android.content.Context
import com.mudassir.memory.audio.SegmentStore
import com.mudassir.memory.data.BugReport
import com.mudassir.memory.data.ClipExporter
import com.mudassir.memory.data.Prefs
import com.mudassir.memory.service.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

class MemoryApp : Application() {
    lateinit var prefs: Prefs
        private set
    lateinit var store: SegmentStore
        private set
    lateinit var exporter: ClipExporter
        private set

    /** Outlives screens and the service, so a save that has started always finishes. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        BugReport.installCrashLogger(this)
        prefs = Prefs(this)
        store = SegmentStore(File(noBackupFilesDir, "buffer"))
        exporter = ClipExporter(this, store)
        Notifications.createChannels(this)
    }
}

val Context.memoryApp: MemoryApp get() = applicationContext as MemoryApp
