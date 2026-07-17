package com.androidchat.app.utils

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.androidchat.app.R
import com.androidchat.app.ui.conversations.ConversationsActivity

object NotificationHelper {

    fun showMessageNotification(context: Context, senderName: String, preview: String) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    Constants.CHANNEL_ID_MESSAGES,
                    Constants.CHANNEL_NAME_MESSAGES,
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }

        val intent = Intent(context, ConversationsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val pending = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, Constants.CHANNEL_ID_MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(senderName)
            .setContentText(preview)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        // Stable id per sender: a push-relay notification and the Firestore listener's
        // own notification for the same message then collapse into one instead of
        // appearing twice.
        manager.notify(senderName.hashCode(), notification)
    }
}
