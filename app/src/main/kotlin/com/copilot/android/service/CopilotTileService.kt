package com.copilot.android.service

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import timber.log.Timber

/** Quick settings tile to toggle the CopilotService on/off. */
class CopilotTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        if (CopilotService.isRunning(applicationContext)) {
            CopilotService.stop(applicationContext)
        } else if (Settings.canDrawOverlays(applicationContext)) {
            CopilotService.start(applicationContext)
        } else {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName"),
            ).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
            return
        }
        updateTileState()
    }

    private fun updateTileState() {
        val tile = qsTile ?: return
        val running = CopilotService.isRunning(applicationContext)
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Copilot"
        tile.subtitle = if (running) "Active" else "Off"
        tile.updateTile()
        Timber.d("Tile updated running=%b", running)
    }
}
