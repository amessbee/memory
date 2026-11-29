package com.mudassir.memory.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException

data class SavedClip(
    val uri: Uri,
    val name: String,
    val addedMs: Long,
    val durationMs: Long,
    val sizeBytes: Long,
)

/**
 * Permanent clips live in shared storage (Recordings/Memory, or Music/Memory on Android 10–11),
 * so they show up in file managers and survive uninstalling the app.
 */
object SavedClips {
    val relativePath: String
        get() = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Environment.DIRECTORY_RECORDINGS else Environment.DIRECTORY_MUSIC) + "/Memory/"

    private const val MIME = "audio/mp4"
    private const val EXTENSION = ".m4a"

    fun insert(context: Context, source: File, title: String, durationMs: Long): SavedClip {
        val resolver = context.contentResolver
        val displayName = sanitize(title) + EXTENSION
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.TITLE, title)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) put(MediaStore.Audio.Media.IS_RECORDING, 1)
        }
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw IOException("Could not create a file in $relativePath")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("Could not write $displayName")
            out.use { stream -> source.inputStream().use { it.copyTo(stream) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return SavedClip(uri, title, System.currentTimeMillis(), durationMs, source.length())
    }

    /**
     * Overwrites [clip]'s audio with [source] (the editor's "Replace original"). Android only lets an
     * app overwrite files it created itself: throws [SecurityException] otherwise.
     */
    fun replace(context: Context, clip: SavedClip, source: File, durationMs: Long): SavedClip {
        val resolver = context.contentResolver
        // While pending, other apps don't see a half-written file; clearing it makes Android re-read the length.
        resolver.update(clip.uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 1) }, null, null)
        try {
            val out = resolver.openOutputStream(clip.uri, "wt") ?: throw IOException("Could not write ${clip.name}")
            out.use { stream -> source.inputStream().use { it.copyTo(stream) } }
        } finally {
            resolver.update(clip.uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        }
        return clip.copy(durationMs = durationMs, sizeBytes = source.length())
    }

    fun query(context: Context): List<SavedClip> {
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
        )
        val clips = mutableListOf<SavedClip>()
        context.contentResolver.query(
            collection,
            projection,
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
            arrayOf(relativePath),
            "${MediaStore.Audio.Media.DATE_ADDED} DESC",
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val dateCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
            val durationCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            while (c.moveToNext()) {
                val uri = ContentUris.withAppendedId(collection, c.getLong(idCol))
                var duration = c.getLong(durationCol)
                if (duration <= 0) duration = probeDuration(context, uri)
                clips += SavedClip(
                    uri = uri,
                    name = c.getString(nameCol).orEmpty().removeSuffix(EXTENSION),
                    addedMs = c.getLong(dateCol) * 1000,
                    durationMs = duration,
                    sizeBytes = c.getLong(sizeCol),
                )
            }
        }
        return clips
    }

    fun rename(context: Context, clip: SavedClip, newName: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, sanitize(newName) + EXTENSION)
            put(MediaStore.MediaColumns.TITLE, newName)
        }
        return runCatching { context.contentResolver.update(clip.uri, values, null, null) > 0 }.getOrDefault(false)
    }

    fun delete(context: Context, clip: SavedClip): Boolean =
        runCatching { context.contentResolver.delete(clip.uri, null, null) > 0 }.getOrDefault(false)

    fun sanitize(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|\r\n\t]"""), "-").trim().take(100).ifEmpty { "Moment" }

    private fun probeDuration(context: Context, uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }
}
