package com.androidchat.app.service

import com.androidchat.app.data.local.AppDatabase
import com.androidchat.app.utils.ActiveChat
import com.androidchat.app.utils.NotificationHelper
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await

class ChatFirebaseMessagingService : FirebaseMessagingService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Push sent by the Cloudflare relay (worker/fcm-relay.js) when someone messages
     * this user. Data-only payload: senderUid, senderName, preview — never message
     * content. The actual (encrypted) message is fetched from Firestore by the
     * listener as usual; this push just wakes the phone and shows the notification.
     */
    override fun onMessageReceived(message: RemoteMessage) {
        val senderUid = message.data["senderUid"]
        val title = message.notification?.title ?: message.data["senderName"] ?: "New message"
        val body = message.notification?.body ?: message.data["preview"] ?: "You have a new message"

        // Stay silent for a chat the user muted or is currently looking at.
        // (FCM delivers on a background thread, so blocking briefly is fine.)
        if (senderUid != null) {
            val suppressed = runBlocking {
                runCatching {
                    val dao = AppDatabase.getInstance(applicationContext).conversationDao()
                    val conv = dao.getConversationWithUser(senderUid) ?: return@runCatching false
                    conv.id == ActiveChat.conversationId || dao.isMuted(conv.id) == true
                }.getOrDefault(false)
            }
            if (suppressed) return
        }
        NotificationHelper.showMessageNotification(applicationContext, title, body)
    }

    /**
     * FCM rotates the device token occasionally. Store it in the user's PRIVATE
     * subcollection (users/{uid}/private/fcm) — owner-only under security rules;
     * the push relay reads it with admin credentials. Never on the public user doc.
     */
    override fun onNewToken(token: String) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        scope.launch {
            runCatching {
                FirebaseFirestore.getInstance().collection("users").document(uid)
                    .collection("private").document("fcm")
                    .set(mapOf("token" to token, "updatedAt" to System.currentTimeMillis()))
                    .await()
            }
        }
    }
}
