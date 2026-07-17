package com.androidchat.app.utils

object Constants {
    // ── AdMob unit IDs ────────────────────────────────────────────────────────
    // Replace these test IDs with real IDs from the AdMob console before release.

    /** Banner shown at the bottom of the Conversations list screen */
    const val ADMOB_BANNER_CONVERSATIONS = "ca-app-pub-4231032317737732/1128073352"

    /** Banner shown at the bottom of the Chat screen */
    const val ADMOB_BANNER_CHAT = "ca-app-pub-4231032317737732/1480682750"

    // ── Firebase collections ──────────────────────────────────────────────────
    const val COLLECTION_USERS = "users"
    const val COLLECTION_MESSAGES = "messages"

    // ── Notification channels ─────────────────────────────────────────────────
    const val CHANNEL_ID_MESSAGES = "chat_messages"
    const val CHANNEL_NAME_MESSAGES = "New Messages"

    // NOTE: the FCM legacy server-key push path was removed — the legacy API was
    // shut down by Google in 2024, and a server key must never ship inside an APK.
    // Message delivery is handled by MessageListenerService's Firestore listeners.

    // ── Push relay ────────────────────────────────────────────────────────────
    /**
     * Cloudflare Worker that sends FCM pushes on our behalf (see worker/README.md).
     * The worker verifies the caller's Firebase ID token, so only signed-in users
     * of this project can trigger a push. Message CONTENT never goes through it —
     * only who sent it and a generic preview.
     */
    const val PUSH_RELAY_URL = "https://androidchat-fcm-relay.androidchat2026.workers.dev/notify"
}
