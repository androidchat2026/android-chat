package com.androidchat.app.ui.conversations

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.androidchat.app.data.local.entities.ConversationEntity
import com.androidchat.app.data.repository.ChatRepository
import kotlinx.coroutines.launch

class ConversationsViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = ChatRepository(app)

    val conversations      = repo.getAllConversations()
    val dmConversations    = repo.getDMConversations()
    val groupConversations = repo.getGroupConversations()

    // NOTE: Firestore listeners are owned exclusively by MessageListenerService.
    // Registering them here too caused duplicate processing and double notifications.

    fun startNewConversation(
        participantId: String,
        participantName: String,
        onDone: (conversationId: String, participantId: String, participantName: String) -> Unit
    ) {
        viewModelScope.launch {
            val conv = repo.getOrCreateConversation(participantId, participantName)
            onDone(conv.id, participantId, participantName)
        }
    }

    /** For DMs: deletes the chat. For groups: clears messages but keeps the group entry. */
    fun deleteConversation(conversationId: String) {
        viewModelScope.launch { repo.deleteConversation(conversationId) }
    }

    /** Pin/mute are device-local: the LiveData list re-sorts itself on change. */
    fun setPinned(conversationId: String, pinned: Boolean) {
        viewModelScope.launch { repo.setPinned(conversationId, pinned) }
    }

    fun setMuted(conversationId: String, muted: Boolean) {
        viewModelScope.launch { repo.setMuted(conversationId, muted) }
    }

    fun clearConversation(conversationId: String) {
        viewModelScope.launch { repo.clearConversationMessages(conversationId) }
    }

    fun createGroupConversation(
        groupId: String,
        groupName: String,
        onDone: (ConversationEntity) -> Unit
    ) {
        viewModelScope.launch {
            onDone(repo.getOrCreateGroupConversation(groupId, groupName))
        }
    }
}
