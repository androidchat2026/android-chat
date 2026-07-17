package com.androidchat.app.data.local.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** SYSTEM = group event notice ("X joined the group") rendered as a centered label. */
enum class MessageType { TEXT, VOICE, IMAGE, SYSTEM }
enum class MessageStatus { SENDING, SENT, DELIVERED, READ }

@Entity(tableName = "messages")
data class MessageEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val senderId: String,
    /** For DMs: other user's UID. For groups: groupId. */
    val recipientId: String,
    val type: MessageType,
    val text: String? = null,
    val voiceNotePath: String? = null,
    val voiceDurationMs: Long = 0L,
    val status: MessageStatus = MessageStatus.SENDING,
    val timestamp: Long = System.currentTimeMillis(),
    val isRead: Boolean = false,
    /** Sender display name — shown in group chats under each received bubble. */
    val senderName: String? = null,
    /**
     * Base64-encoded image — LEGACY. Kept so photos received before the file-based
     * storage change still render. New IMAGE messages populate [imagePath] instead.
     */
    val imageBase64: String? = null,
    /** Absolute path to the image file on disk (for IMAGE type messages). */
    val imagePath: String? = null,
    /** Set when this message is a reply — the id of the message being replied to. */
    val replyToId: String? = null,
    /** Snapshot of the replied-to message's preview text, so the quote survives deletion. */
    val replyToText: String? = null,
    /** Snapshot of who wrote the replied-to message. */
    val replyToSender: String? = null
)
