package com.mudassir.memory.data

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import com.mudassir.memory.memoryApp
import com.mudassir.memory.ml.SpeakerStatus
import com.mudassir.memory.service.RecorderStatus
import com.mudassir.memory.ui.Fmt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Crashes are written to a file as they happen, so they survive the process dying. A bug report
 * bundles the last few with the app's own log (Android only lets an app read its own lines) and
 * hands it to an app of the user's choice. Nothing is sent anywhere by Memory itself.
 */
object BugReport {
    private const val MAX_CRASHES = 5

    private fun crashDir(context: Context) = File(context.filesDir, "crashes")

    /** Call once from Application.onCreate. */
    fun installCrashLogger(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { writeCrash(app, thread, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun writeCrash(context: Context, thread: Thread, error: Throwable) {
        val dir = crashDir(context).apply { mkdirs() }
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }
        File(dir, "crash_${System.currentTimeMillis()}.txt")
            .writeText("${stamp(System.currentTimeMillis())} on thread \"${thread.name}\" (${versionName(context)})\n$trace")
        dir.listFiles()?.sortedByDescending { it.name }?.drop(MAX_CRASHES)?.forEach { it.delete() }
    }

    fun versionName(context: Context): String {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return "${info.versionName} (${info.longVersionCode})"
    }

    /** Writes the report and opens the share sheet. */
    suspend fun share(context: Context) {
        val file = withContext(Dispatchers.IO) { write(context) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.reports", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "Memory bug report")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(file.name, uri)
        context.startActivity(Intent.createChooser(send, "Share bug report").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun write(context: Context): File {
        val app = context.memoryApp
        val now = System.currentTimeMillis()
        val text = buildString {
            appendLine("Memory bug report, ${stamp(now)}")
            appendLine("App ${versionName(context)} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine()
            appendLine("Recorder: ${RecorderStatus.state.value}")
            appendLine("Speaker colours: on=${app.prefs.speakerColors} ${SpeakerStatus.state.value}")
            appendLine("Settings: block ${app.prefs.blockMinutes} min, colours ${app.prefs.maxColors}, threshold ${app.prefs.voiceMatchThreshold}, trash limit ${app.prefs.trashLimitMb} MB")
            appendLine(
                "Storage: buffer ${Fmt.bytes(app.store.bufferBytes())} in ${app.store.list().size} segments, " +
                    "trash ${Fmt.bytes(app.store.trashBytes())}, free ${Fmt.bytes(app.store.freeBytes())}",
            )
            val crashes = crashDir(context).listFiles()?.sortedByDescending { it.name }.orEmpty()
            appendLine()
            appendLine("== Crashes (${crashes.size}, newest first) ==")
            crashes.forEach { appendLine(it.readText()) }
            appendLine()
            appendLine("== Log ==")
            append(readOwnLog())
        }
        val dir = File(context.cacheDir, "reports").apply {
            mkdirs()
            listFiles()?.forEach { it.delete() }
        }
        return File(dir, "memory-report-${SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date(now))}.txt")
            .apply { writeText(text) }
    }

    private fun readOwnLog(): String = runCatching {
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "4000").redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor(5, TimeUnit.SECONDS)
        out
    }.getOrElse { "(couldn't read the log: ${it.message})" }

    private fun stamp(ms: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date(ms))
}
