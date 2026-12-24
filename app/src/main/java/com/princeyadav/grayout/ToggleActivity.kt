package com.princeyadav.grayout

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.princeyadav.grayout.scheduling.startServiceIfNeeded
import com.princeyadav.grayout.service.GrayscaleManager

/**
 * The "Switch grayscale" launcher shortcut. Draws nothing: it flips grayscale like the Quick
 * Settings tile does and closes, so the user stays on the home screen.
 */
class ToggleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val manager = GrayscaleManager(this)
        val wrote = manager.setGrayscale(!manager.isGrayscaleEnabled())
        // Without the permission the shortcut would look dead, so open Home, which offers setup.
        if (!wrote && !manager.canWriteSecureSettings()) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            // The service arms automatic restore after a switch to color, and ends a break after a switch to gray.
            startServiceIfNeeded()
        }
        finish()
    }
}
