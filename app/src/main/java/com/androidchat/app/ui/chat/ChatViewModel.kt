package com.androidchat.app.ui.chat

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.androidchat.app.data.local.entities.MessageEntity
import com.androidchat.app.data.local.entities.MessageType
import com.androidchat.app.data.repository.ChatRepository
import kotlinx.coroutines.launch
import java.io.File

class ChatViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = ChatRepository(app)

    val isSending = MutableLiveData(false)
    val error = MutableLiveData<String?>()

    fun getMessages(conversationId: String) = repo.getMessages(conversationId)

    /**
     * [replyToSenderName] is resolved by the caller, not read off the message: DM messages
     * carry no senderName (only group messages do), so relying on the entity would label
     * every DM quote with a placeholder.
     */
    fun sendText(
        conversationId: String,
        recipientId: String,
        text: String,
        replyTo: MessageEntity? = null,
        replyToSenderName: String? = null
    ) {
        viewModelScope.launch {
            isSending.value = true
            runCatching {
                repo.sendTextMessage(
                    conversationId, recipientId, text,
                    replyToId = replyTo?.id,
                    replyToText = replyTo?.let { previewOf(it) },
                    replyToSender = replyToSenderName
                )
            }.onFailure { error.value = it.message }
            isSending.value = false
        }
    }

    /** Short quotable preview of a message, whatever its type. */
    private fun previewOf(msg: MessageEntity): String = when (msg.type) {
        MessageType.VOICE -> "🎤 Voice note"
        MessageType.IMAGE -> "📷 Photo"
        else -> msg.text?.take(120) ?: ""
    }

    fun sendVoice(conversationId: String, recipientId: String, file: File, durationMs: Long) {
        viewModelScope.launch {
            isSending.value = true
            runCatching { repo.sendVoiceNote(conversationId, recipientId, file, durationMs) }
                .onFailure { error.value = it.message }
            isSending.value = false
        }
    }

    fun sendGroupText(
        conversationId: String,
        groupId: String,
        text: String,
        myName: String,
        replyTo: MessageEntity? = null,
        replyToSenderName: String? = null
    ) {
        viewModelScope.launch {
            isSending.value = true
            runCatching {
                repo.sendGroupTextMessage(
                    conversationId, groupId, text, myName,
                    replyToId = replyTo?.id,
                    replyToText = replyTo?.let { previewOf(it) },
                    replyToSender = replyToSenderName ?: replyTo?.senderName
                )
            }.onFailure { error.value = it.message }
            isSending.value = false
        }
    }

    /** Local-only message search across all chats — costs no Firestore reads. */
    suspend fun searchMessages(query: String) = repo.searchMessages(query)

    suspend fun getConversation(conversationId: String) = repo.getConversation(conversationId)

    fun sendGroupVoice(conversationId: String, groupId: String, file: File, durationMs: Long, myName: String) {
        viewModelScope.launch {
            isSending.value = true
            runCatching { repo.sendGroupVoiceNote(conversationId, groupId, file, durationMs, myName) }
                .onFailure { error.value = it.message }
            isSending.value = false
        }
    }

    fun sendImage(conversationId: String, recipientId: String, imageBase64: String) {
        viewModelScope.launch {
            runCatching { repo.sendImageMessage(conversationId, recipientId, imageBase64) }
                .onFailure { error.value = it.message }
        }
    }

    fun sendGroupImage(conversationId: String, groupId: String, imageBase64: String, myName: String) {
        viewModelScope.launch {
            runCatching { repo.sendGroupImageMessage(conversationId, groupId, imageBase64, myName) }
                .onFailure { error.value = it.message }
        }
    }

    fun markGroupLeft(groupId: String) {
        viewModelScope.launch { runCatching { repo.markGroupLeft(groupId) } }
    }

    fun clearConversation(conversationId: String) {
        viewModelScope.launch { runCatching { repo.clearConversationMessages(conversationId) } }
    }

    fun deleteConversation(conversationId: String) {
        viewModelScope.launch { runCatching { repo.deleteConversation(conversationId) } }
    }

    fun markRead(conversationId: String) {
        viewModelScope.launch { repo.markConversationRead(conversationId) }
    }

    /** Removes a message from this device only — the other side keeps their copy. */
    fun deleteMessageLocally(msg: MessageEntity) {
        viewModelScope.launch { runCatching { repo.deleteMessageLocally(msg) } }
    }

    /** Chats a message can be forwarded to — everything except the current one. */
    suspend fun getForwardTargets(excludeConversationId: String) =
        repo.getForwardTargets(excludeConversationId)

    fun forwardMessage(
        msg: MessageEntity,
        target: com.androidchat.app.data.local.entities.ConversationEntity,
        myName: String
    ) {
        viewModelScope.launch {
            runCatching { repo.forwardMessage(msg, target, myName) }
                .onFailure { error.value = it.message ?: "Failed to forward" }
        }
    }
}
