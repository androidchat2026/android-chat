package com.androidchat.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.google.firebase.auth.FirebaseAuth

/**
 * Restarts the message-listener foreground service after the device reboots, so a
 * signed-in user keeps receiving message notifications without having to open the app.
 *
 * Only starts the service if a user is actually signed in. The start is wrapped in a
 * try/catch because Android 12+ restricts starting foreground services from the
 * background; if it's blocked, the service simply starts the next time the app opens.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON") return

        if (FirebaseAuth.getInstance().currentUser == null) return

        try {
            ContextCompat.startForegroundService(
                context, Intent(context, MessageListenerService::class.java)
            )
        } catch (_: Exception) {
            // Background FGS start blocked (Android 12+) — will start when the app is opened.
        }
    }
}
