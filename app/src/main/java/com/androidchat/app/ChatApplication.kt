package com.androidchat.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import com.androidchat.app.utils.Constants
import com.google.android.gms.ads.MobileAds
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory

class ChatApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        // App Check: attaches a Play Integrity attestation to every Firebase request.
        // Enforcement is deliberately left OFF in the Firebase console until enough
        // installed clients run this version — flipping it on earlier would cut off
        // users on older builds. Debug/sideloaded builds can't attest; that's fine
        // while enforcement is off.
        FirebaseAppCheck.getInstance()
            .installAppCheckProviderFactory(PlayIntegrityAppCheckProviderFactory.getInstance())

        // Restore dark/light theme preference
        val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
        val isDark = prefs.getBoolean("dark_mode", false)
        AppCompatDelegate.setDefaultNightMode(
            if (isDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )

        // Initialise AdMob SDK once at app start (required before loading any ad)
        MobileAds.initialize(this)

        // Create notification channel for incoming messages (Android 8+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                Constants.CHANNEL_ID_MESSAGES,
                Constants.CHANNEL_NAME_MESSAGES,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifications for incoming chat messages and voice notes"
                enableVibration(true)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }
}
