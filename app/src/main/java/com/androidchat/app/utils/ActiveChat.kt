package com.androidchat.app.utils

/**
 * Tracks which conversation is currently visible on screen, so incoming-message
 * notifications for that conversation can be suppressed. Set in ChatActivity's
 * onResume, cleared in onPause.
 */
object ActiveChat {
    @Volatile
    var conversationId: String? = null
}
