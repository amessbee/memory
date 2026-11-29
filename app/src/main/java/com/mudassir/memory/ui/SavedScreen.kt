package com.mudassir.memory.ui

import android.app.Application
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewModelScope
import com.mudassir.memory.data.SavedClip
import com.mudassir.memory.data.SavedClips
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SavedViewModel(application: Application) : AndroidViewModel(application) {
    var clips by mutableStateOf<List<SavedClip>>(emptyList())
        private set
    var loaded by mutableStateOf(false)
        private set
    /** The clip loaded in the player (playing or paused), if any. */
    var playing by mutableStateOf<Uri?>(null)
        private set
    var paused by mutableStateOf(false)
        private set
    var positionMs by mutableLongStateOf(0L)
        private set
    var durationMs by mutableLongStateOf(0L)
        private set

    private var player: MediaPlayer? = null
    private var ticker: Job? = null

    fun load() {
        viewModelScope.launch {
            clips = withContext(Dispatchers.IO) { runCatching { SavedClips.query(getApplication()) }.getOrDefault(emptyList()) }
            loaded = true
        }
    }

    /** Play, pause, or resume. */
    fun toggle(clip: SavedClip) {
        val mp = player
        when {
            playing != clip.uri || mp == null -> play(clip)
            paused -> {
                mp.start()
                paused = false
            }
            else -> {
                mp.pause()
                paused = true
            }
        }
    }

    fun seekTo(fraction: Float) {
        val mp = player ?: return
        val target = (fraction.coerceIn(0f, 1f) * durationMs).toLong()
        mp.seekTo(target, MediaPlayer.SEEK_CLOSEST)
        positionMs = target
    }

    private fun play(clip: SavedClip) {
        stop()
        val mp = MediaPlayer()
        try {
            mp.setDataSource(getApplication(), clip.uri)
            mp.prepare()
        } catch (_: Exception) {
            mp.release()
            return
        }
        mp.setOnCompletionListener { stop() }
        mp.start()
        player = mp
        playing = clip.uri
        paused = false
        positionMs = 0
        durationMs = mp.duration.toLong().coerceAtLeast(1)
        ticker = viewModelScope.launch {
            while (isActive) {
                if (!paused) positionMs = mp.currentPosition.toLong()
                delay(100)
            }
        }
    }

    fun stop() {
        ticker?.cancel()
        ticker = null
        player?.let {
            runCatching { it.stop() }
            it.release()
        }
        player = null
        playing = null
        paused = false
        positionMs = 0
    }

    fun rename(clip: SavedClip, name: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { SavedClips.rename(getApplication(), clip, name) }
            load()
        }
    }

    fun delete(clip: SavedClip) {
        if (playing == clip.uri) stop()
        viewModelScope.launch {
            withContext(Dispatchers.IO) { SavedClips.delete(getApplication(), clip) }
            load()
        }
    }

    override fun onCleared() = stop()
}

@Composable
fun SavedScreen(vm: SavedViewModel, contentPadding: PaddingValues, onEdit: (SavedClip) -> Unit) {
    val context = LocalContext.current
    val formatter = remember { TimeFormatter(context) }
    LifecycleResumeEffect(Unit) {
        vm.load()
        onPauseOrDispose { vm.stop() }
    }
    var renaming by remember { mutableStateOf<SavedClip?>(null) }
    var deleting by remember { mutableStateOf<SavedClip?>(null) }

    if (vm.loaded && vm.clips.isEmpty()) {
        Box(
            Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .padding(32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "No saved moments yet.\n\nWhen something funny happens, tap “Save the last 1 min” on the Record tab or in the notification.",
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = contentPadding) {
        item {
            Text(
                "Saved in ${SavedClips.relativePath} on this phone",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
        items(vm.clips, key = { it.uri.toString() }) { clip ->
            val isLoaded = vm.playing == clip.uri
            val isPlaying = isLoaded && !vm.paused
            var menuOpen by remember { mutableStateOf(false) }
            ListItem(
                leadingContent = {
                    FilledTonalIconButton(onClick = { vm.toggle(clip) }) {
                        Icon(
                            if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                        )
                    }
                },
                headlineContent = { Text(clip.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                supportingContent = {
                    Column {
                        Text("${formatter.dayAndTime(clip.addedMs)} · ${Fmt.duration(clip.durationMs)}")
                        if (isLoaded) SeekBar(vm)
                    }
                },
                trailingContent = {
                    Box {
                        IconButton(onClick = { menuOpen = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "More") }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("Share") },
                                leadingIcon = { Icon(Icons.Filled.Share, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    val send = Intent(Intent.ACTION_SEND)
                                        .setType("audio/mp4")
                                        .putExtra(Intent.EXTRA_STREAM, clip.uri)
                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    context.startActivity(Intent.createChooser(send, clip.name))
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Edit") },
                                leadingIcon = { Icon(Icons.Filled.ContentCut, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    vm.stop()
                                    onEdit(clip)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Rename") },
                                leadingIcon = { Icon(Icons.Filled.Edit, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    renaming = clip
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Delete") },
                                leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    deleting = clip
                                },
                            )
                        }
                    }
                },
            )
            HorizontalDivider()
        }
    }

    renaming?.let { clip ->
        var name by remember(clip) { mutableStateOf(clip.name) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Rename") },
            text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    if (name.isNotBlank()) vm.rename(clip, name.trim())
                    renaming = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }

    deleting?.let { clip ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this moment?") },
            text = { Text("“${clip.name}” will be removed from your phone.") },
            confirmButton = {
                TextButton(onClick = {
                    vm.delete(clip)
                    deleting = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

/** Drag (or tap) to jump anywhere in the clip. */
@Composable
private fun SeekBar(vm: SavedViewModel) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val duration = vm.durationMs.coerceAtLeast(1)
    val fraction = dragging ?: (vm.positionMs.toFloat() / duration)
    Column {
        Slider(
            value = fraction.coerceIn(0f, 1f),
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let(vm::seekTo)
                dragging = null
            },
            modifier = Modifier.height(32.dp),
        )
        Row {
            Text(
                Fmt.clock((fraction * duration).toLong()),
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.weight(1f),
            )
            Text(Fmt.clock(duration), style = MaterialTheme.typography.labelSmall)
        }
    }
}
