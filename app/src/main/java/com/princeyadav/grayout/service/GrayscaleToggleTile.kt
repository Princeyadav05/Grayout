package com.princeyadav.grayout.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.princeyadav.grayout.MainActivity
import com.princeyadav.grayout.R
import com.princeyadav.grayout.scheduling.startServiceIfNeeded

class GrayscaleToggleTile : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        // The write stays on this thread: the service cannot be destroyed until onClick
        // returns, so closing the shade at once cannot drop the write or its correction.
        // Without WRITE_SECURE_SETTINGS, open the app (Home), whose attention badge
        // routes on to ADB setup.
        if (!applyTileTap(GrayscaleManager(this)) { showTile(canWrite = true, isEnabled = it) }) {
            launchSetup()
        } else if (!GrayoutService.isRunning.value || isOnColorBreak()) {
            // Only the service arms automatic restore after a switch to color, and ends a break
            // after a switch to gray.
            startServiceIfNeeded()
        }
    }

    private fun updateTile() {
        val manager = GrayscaleManager(this)
        val canWrite = manager.canWriteSecureSettings()
        showTile(canWrite, isEnabled = canWrite && manager.isGrayscaleEnabled())
    }

    private fun showTile(canWrite: Boolean, isEnabled: Boolean) {
        val tile = qsTile ?: return
        // Kept STATE_INACTIVE (not STATE_UNAVAILABLE) when permission is missing so the
        // tile stays clickable and onClick can route to setup; the subtitle is the cue.
        tile.state = if (isEnabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Grayscale"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                !canWrite -> "Setup needed"
                isEnabled -> "On"
                else -> "Off"
            }
        }
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile)
        tile.updateTile()
    }
}

/**
 * Shows the tapped state before the write, so the tile reacts at once, and shows the real
 * state again if the write does not stick. Returns false, with nothing shown or written,
 * when the permission is missing.
 */
internal fun applyTileTap(grayscale: GrayscaleController, show: (Boolean) -> Unit): Boolean {
    if (!grayscale.canWriteSecureSettings()) return false
    val target = !grayscale.isGrayscaleEnabled()
    show(target)
    if (!grayscale.setGrayscale(target)) show(grayscale.isGrayscaleEnabled())
    return true
}

/** Opens the app (Home routes on to ADB setup) and collapses Quick Settings. */
internal fun TileService.launchSetup() {
    val intent = Intent(this, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    // startActivityAndCollapse(Intent) throws on API 34+; use the PendingIntent overload there.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        startActivityAndCollapse(
            PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        )
    } else {
        // The PendingIntent overload only exists on API 34+; the Intent overload is
        // the only option on 26-33, deprecated-in-34 notwithstanding.
        @Suppress("DEPRECATION")
        @SuppressLint("StartActivityAndCollapseDeprecated")
        startActivityAndCollapse(intent)
    }
}
