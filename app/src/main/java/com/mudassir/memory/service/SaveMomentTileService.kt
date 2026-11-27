package com.mudassir.memory.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.mudassir.memory.MainActivity

/** Quick Settings tile: swipe down, tap "Save moment", and the last 2 minutes are kept. */
class SaveMomentTileService : TileService() {
    override fun onStartListening() {
        val tile = qsTile ?: return
        val running = RecorderStatus.state.value.running
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = if (running) "Last $SECONDS_LABEL" else "Not recording"
        tile.updateTile()
    }

    override fun onClick() {
        if (RecorderStatus.state.value.running) {
            RecorderService.saveLast(this, SECONDS)
        } else {
            openApp()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private companion object {
        const val SECONDS = 120
        const val SECONDS_LABEL = "2 min"
    }
}
