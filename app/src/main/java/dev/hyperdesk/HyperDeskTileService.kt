package dev.hyperdesk

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile to toggle HyperDesk on or off — handy before mirroring the phone
 * to a TV or Chromecast without desktop mode taking over.
 */
class HyperDeskTileService : TileService() {
    companion object {
        fun requestUpdate(ctx: Context) {
            try {
                requestListeningState(ctx.applicationContext, ComponentName(ctx.applicationContext, HyperDeskTileService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        Prefs.init(this)
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        Prefs.init(this)
        Sys.setEnabled(this, !Prefs.enabled)
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val on = Prefs.enabled
        tile.label = "HyperDesk"
        tile.subtitle = when {
            !on -> "Off"
            DeskService.instance?.desk != null -> "Active"
            else -> "On"
        }
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }
}
