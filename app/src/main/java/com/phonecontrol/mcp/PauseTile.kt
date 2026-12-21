package com.phonecontrol.mcp

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: one tap pauses or resumes AI control. */
class PauseTile : TileService() {
    override fun onStartListening() { render() }

    override fun onClick() {
        val on = !Prefs.enabled(this)
        Prefs.setEnabled(this, on)
        Prefs.addLog(if (on) "Control turned ON (tile)" else "Control PAUSED (tile)")
        ControlService.instance?.updateNotification()
        render()
    }

    private fun render() {
        val t = qsTile ?: return
        val on = Prefs.enabled(this)
        t.label = "AI control"
        if (android.os.Build.VERSION.SDK_INT >= 29) t.subtitle = if (on) "On" else "Paused"
        t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.updateTile()
    }
}
