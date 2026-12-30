package uk.usyless.usysnap.snapkey

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.launch
import uk.usyless.usysnap.UsySnapApp
import uk.usyless.usysnap.ui.MainActivity

/**
 * Quick Settings tile to toggle the Snap Key listener on or off.
 * Turning on opens MainActivity briefly so Android 17 grants foreground logcat + mic WIU access.
 */
class SnapKeyTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (SnapKeyListenerService.isRunning) {
            (application as? UsySnapApp)?.let { app ->
                app.appScope.launch {
                    app.container.settingsRepository.setListenerDesired(false)
                }
            }
            SnapKeyListenerService.stop(this)
            updateTile(running = false)
        } else {
            val intent = Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_START_LISTENER, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pi = PendingIntent.getActivity(
                this,
                42,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pi)
        }
    }

    private fun updateTile(running: Boolean = SnapKeyListenerService.isRunning) {
        val tile = qsTile ?: return
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = if (running) "Listening" else "Off"
        tile.updateTile()
    }
}
