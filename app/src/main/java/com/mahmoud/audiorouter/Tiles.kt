package com.mahmoud.audiorouter

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** The single Quick Settings tile: on = apply the dropdown choices, off = media from the phone speaker, calls from the earpiece. */
class HearingTile : TileService() {

    override fun onStartListening() = refresh()

    override fun onClick() {
        if (!Prefs.armed(this)) {
            Prefs.setArmed(this, true)
            Prefs.setToHearing(this, true)
        } else {
            Prefs.setToHearing(this, !Prefs.toHearing(this))
        }
        refresh()
        val app = applicationContext
        Thread {
            if (Router.awaitBinder(3000)) Router.applyAll(app, true)
        }.start()
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val armed = Prefs.armed(this)
        val on = armed && Prefs.toHearing(this)
        tile.label = "السماعة الطبية"
        tile.subtitle = when {
            !armed -> "متوقف"
            on -> "مفعّل"
            else -> "من الجوال"
        }
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }
}
