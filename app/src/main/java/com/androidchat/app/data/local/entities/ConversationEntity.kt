package com.androidchat.app.data.local.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey val id: String,
    /** For DMs: the other user's UID. For groups: the Firestore groupId. */
    val participantId: String,
    /** For DMs: display name. For groups: group name. */
    val participantName: String,
    val participantAvatarUrl: String? = null,
    val lastMessageText: String? = null,
    val lastMessageType: MessageType = MessageType.TEXT,
    val lastMessageTimestamp: Long = 0L,
    val unreadCount: Int = 0,
    val updatedAt: Long = System.currentTimeMillis(),
    val isGroup: Boolean = false,
    val groupId: String? = null,
    /** True once the user has left this group — chat becomes read-only and fully deletable. */
    val isLeftGroup: Boolean = false,
    /** Pinned chats sort above everything else in the list. Local-only. */
    val isPinned: Boolean = false,
    /** Muted chats never raise a notification. Local-only. */
    val isMuted: Boolean = false
)
