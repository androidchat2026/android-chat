package com.androidchat.app.data.repository

import android.content.Context
import com.androidchat.app.data.local.AppDatabase
import com.androidchat.app.data.local.entities.*
import com.androidchat.app.data.remote.FirebaseMessage
import com.androidchat.app.data.remote.FirebaseRepository
import com.androidchat.app.utils.ActiveChat
import com.androidchat.app.utils.CryptoUtils
import com.androidchat.app.utils.NotificationHelper
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import javax.crypto.spec.SecretKeySpec

class ChatRepository(private val context: Context) {

    private companion object {
        /** Backoff caps at 2s..32s — beyond that the failure isn't a propagation race. */
        const val MAX_GROUP_LISTEN_RETRIES = 5
    }

    private val db = AppDatabase.getInstance(context)
    val firebase = FirebaseRepository()
    private var messageListener: ListenerRegistration? = null
    private var receiptListener: ListenerRegistration? = null
    private val groupConvMutex = Mutex()
    private val groupListeners = mutableListOf<ListenerRegistration>()
    /** groupId → group name, to avoid a Firestore read on every incoming group message. */
    private val groupNameCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Fire-and-forget scope for push-relay calls — they must never delay or fail a send. */
    private val notifyScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    @Volatile private var cachedMyName: String? = null

    val currentUserId get() = firebase.currentUserId

    // ── Conversations ─────────────────────────────────────────────────────────

    fun getAllConversations()   = db.conversationDao().getAllConversations()
    fun getDMConversations()    = db.conversationDao().getDMConversations()
    fun getGroupConversations() = db.conversationDao().getGroupConversations()

    // ── Local-only chat settings (never touch Firestore) ──────────────────────

    suspend fun setPinned(conversationId: String, pinned: Boolean) =
        db.conversationDao().setPinned(conversationId, pinned)

    suspend fun setMuted(conversationId: String, muted: Boolean) =
        db.conversationDao().setMuted(conversationId, muted)

    /** Search every stored message on this device. Costs no Firestore reads. */
    suspend fun searchMessages(query: String): List<MessageEntity> =
        if (query.isBlank()) emptyList() else db.messageDao().searchMessages(query.trim())

    /**
     * Deletes a message from this device only. The server copy is already transient
     * (purged after delivery), and the other participant keeps theirs — so this is
     * "delete for me", not "delete for everyone".
     */
    suspend fun deleteMessageLocally(msg: MessageEntity) {
        msg.imagePath?.let { runCatching { File(it).delete() } }
        msg.voiceNotePath?.let { runCatching { File(it).delete() } }
        db.messageDao().delete(msg)
    }

    suspend fun getConversation(conversationId: String): ConversationEntity? =
        db.conversationDao().getConversationById(conversationId)

    /** Chats a message can be forwarded into — all except the current one and left groups. */
    suspend fun getForwardTargets(excludeConversationId: String): List<ConversationEntity> =
        db.conversationDao().getAllConversationsList()
            .filter { it.id != excludeConversationId && !it.isLeftGroup }

    /**
     * Forwards a message by sending its content as a brand-new message to another chat.
     * The forward is a fresh send (not a server-side copy), which matches how the
     * transient message model works — the original doc is already gone from Firestore.
     */
    suspend fun forwardMessage(
        msg: MessageEntity,
        target: ConversationEntity,
        myName: String
    ) {
        when (msg.type) {
            MessageType.TEXT -> {
                val text = msg.text ?: return
                if (target.isGroup) {
                    sendGroupTextMessage(target.id, target.groupId ?: return, text, myName)
                } else {
                    sendTextMessage(target.id, target.participantId, text)
                }
            }
            MessageType.IMAGE -> {
                // Re-read the photo off disk and send it as a new image message.
                val path = msg.imagePath ?: return
                val bytes = runCatching { File(path).readBytes() }.getOrNull() ?: return
                val base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                if (target.isGroup) {
                    sendGroupImageMessage(target.id, target.groupId ?: return, base64, myName)
                } else {
                    sendImageMessage(target.id, target.participantId, base64)
                }
            }
            else -> Unit // voice/system are not forwardable
        }
    }

    suspend fun getOrCreateConversation(
        participantId: String,
        participantName: String,
        avatarUrl: String? = null
    ): ConversationEntity {
        val existing = db.conversationDao().getConversationWithUser(participantId)
        if (existing != null) {
            // Fix stale UID-as-name entries written by older builds
            if (existing.participantName == participantId && participantName != participantId) {
                val fixed = existing.copy(participantName = participantName)
                db.conversationDao().update(fixed)
                return fixed
            }
            return existing
        }
        val conv = ConversationEntity(
            id = UUID.randomUUID().toString(),
            participantId = participantId,
            participantName = participantName,
            participantAvatarUrl = avatarUrl,
            isGroup = false
        )
        db.conversationDao().insert(conv)
        return conv
    }

    suspend fun getOrCreateGroupConversation(groupId: String, groupName: String): ConversationEntity {
        return groupConvMutex.withLock {
        db.conversationDao().getGroupConversation(groupId)?.let { return@withLock it }
        val conv = ConversationEntity(
            id = UUID.randomUUID().toString(),
            participantId = groupId,
            participantName = groupName,
            isGroup = true,
            groupId = groupId
        )
        db.conversationDao().insert(conv)
        conv
        }
    }

    // ── Messages ──────────────────────────────────────────────────────────────

    fun getMessages(conversationId: String) = db.messageDao().getMessagesForConversation(conversationId)

    suspend fun sendTextMessage(
        conversationId: String,
        recipientId: String,
        text: String,
        replyToId: String? = null,
        replyToText: String? = null,
        replyToSender: String? = null
    ) {
        val myUid = currentUserId ?: return
        val id = UUID.randomUUID().toString()
        val entity = MessageEntity(
            id = id, conversationId = conversationId, senderId = myUid,
            recipientId = recipientId, type = MessageType.TEXT, text = text,
            status = MessageStatus.SENDING,
            replyToId = replyToId, replyToText = replyToText, replyToSender = replyToSender
        )
        db.messageDao().insert(entity)
        firebase.sendTextMessage(FirebaseMessage(
            id = id, senderId = myUid, recipientId = recipientId,
            type = "text", text = text, timestamp = entity.timestamp,
            replyToId = replyToId, replyToText = replyToText, replyToSender = replyToSender
        ))
        db.messageDao().updateStatus(id, MessageStatus.SENT)
        updateConversationLastMessage(conversationId, text, MessageType.TEXT)
        pushNotifyDm(recipientId, "New message")
    }

    suspend fun sendVoiceNote(conversationId: String, recipientId: String, localFile: File, durationMs: Long) {
        val myUid = currentUserId ?: return
        val id = UUID.randomUUID().toString()
        val entity = MessageEntity(
            id = id, conversationId = conversationId, senderId = myUid,
            recipientId = recipientId, type = MessageType.VOICE,
            voiceNotePath = localFile.absolutePath, voiceDurationMs = durationMs,
            status = MessageStatus.SENDING
        )
        db.messageDao().insert(entity)
        firebase.sendVoiceMessage(id, localFile, recipientId, durationMs)
        db.messageDao().updateStatus(id, MessageStatus.SENT)
        updateConversationLastMessage(conversationId, "🎤 Voice note", MessageType.VOICE)
        pushNotifyDm(recipientId, "🎤 Voice note")
    }

    suspend fun sendImageMessage(conversationId: String, recipientId: String, imageBase64: String) {
        val myUid = currentUserId ?: return
        val id = UUID.randomUUID().toString()
        val path = saveImageFile(id, android.util.Base64.decode(imageBase64, android.util.Base64.NO_WRAP))
        val entity = MessageEntity(
            id = id, conversationId = conversationId, senderId = myUid,
            recipientId = recipientId, type = MessageType.IMAGE,
            imagePath = path, status = MessageStatus.SENDING
        )
        db.messageDao().insert(entity)
        firebase.sendImageMessage(id, imageBase64, recipientId)
        db.messageDao().updateStatus(id, MessageStatus.SENT)
        updateConversationLastMessage(conversationId, "📷 Photo", MessageType.IMAGE)
        pushNotifyDm(recipientId, "📷 Photo")
    }

    suspend fun sendGroupImageMessage(conversationId: String, groupId: String, imageBase64: String, myName: String) {
        val id = UUID.randomUUID().toString()
        val path = saveImageFile(id, android.util.Base64.decode(imageBase64, android.util.Base64.NO_WRAP))
        val entity = MessageEntity(
            id = id, conversationId = conversationId,
            senderId = currentUserId ?: return,
            recipientId = groupId, type = MessageType.IMAGE,
            imagePath = path, status = MessageStatus.SENDING, senderName = myName
        )
        db.messageDao().insert(entity)
        firebase.sendGroupImageMessage(groupId, id, myName, imageBase64)
        db.messageDao().updateStatus(id, MessageStatus.SENT)
        updateConversationLastMessage(conversationId, "📷 Photo", MessageType.IMAGE)
        pushNotifyGroup(groupId, myName, "📷 Photo")
    }

    /**
     * Writes a photo to internal storage and returns its path. Photos used to be stored
     * as base64 text inside the Room database, which bloated the DB (slowing every query)
     * and forced a full-size decode on the UI thread. They now live on disk, with only
     * the path in the DB, and are loaded/cached asynchronously by Glide.
     */
    private fun saveImageFile(messageId: String, bytes: ByteArray): String {
        val dir = File(context.filesDir, "images").apply { mkdirs() }
        val file = File(dir, "$messageId.jpg")
        file.writeBytes(bytes)
        return file.absolutePath
    }

    // ── Group messages ────────────────────────────────────────────────────────

    suspend fun sendGroupTextMessage(
        conversationId: String,
        groupId: String,
        text: String,
        myName: String,
        replyToId: String? = null,
        replyToText: String? = null,
        replyToSender: String? = null
    ) {
        val id = UUID.randomUUID().toString()
        val entity = MessageEntity(
            id = id,
            conversationId = conversationId,
            senderId = currentUserId ?: return,
            recipientId = groupId,
            type = MessageType.TEXT,
            text = text,
            status = MessageStatus.SENDING,
            senderName = myName,
            replyToId = replyToId, replyToText = replyToText, replyToSender = replyToSender
        )
        db.messageDao().insert(entity)
        firebase.sendGroupMessage(
            groupId, id, myName, "text", text, null, 0,
            replyToId, replyToText, replyToSender
        )
        db.messageDao().updateStatus(id, MessageStatus.SENT)
        updateConversationLastMessage(conversationId, text, MessageType.TEXT)
        pushNotifyGroup(groupId, myName, "New message")
    }

    suspend fun sendGroupVoiceNote(conversationId: String, groupId: String, localFile: File, durationMs: Long, myName: String) {
        val id = UUID.randomUUID().toString()
        val entity = MessageEntity(
            id = id,
            conversationId = conversationId,
            senderId = currentUserId ?: return,
            recipientId = groupId,
            type = MessageType.VOICE,
            voiceNotePath = localFile.absolutePath,
            voiceDurationMs = durationMs,
            status = MessageStatus.SENDING,
            senderName = myName
        )
        db.messageDao().insert(entity)
        val bytes = localFile.readBytes()
        val base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        firebase.sendGroupMessage(groupId, id, myName, "voice", null, base64, durationMs)
        db.messageDao().updateStatus(id, MessageStatus.SENT)
        updateConversationLastMessage(conversationId, "🎤 Voice note", MessageType.VOICE)
        pushNotifyGroup(groupId, myName, "🎤 Voice note")
    }

    // ── Incoming DM listener ──────────────────────────────────────────────────

    fun startListeningForMessages(scope: CoroutineScope) {
        val uid = currentUserId ?: return
        messageListener = firebase.listenForIncomingMessages(uid) { msg ->
            scope.launch(Dispatchers.IO) {
                try {
                    handleIncomingMessage(msg)
                } catch (e: Exception) {
                    runCatching { firebase.markMessageConsumed(msg.id) }
                }
            }
        }
        // Watch our own sent messages for delivery/read receipts written by the recipient.
        receiptListener = firebase.listenForSentMessageReceipts(uid) { messageId, status ->
            scope.launch(Dispatchers.IO) { runCatching { applyReceipt(messageId, status) } }
        }
    }

    /** Applies a delivered/read receipt to a local sent message, never downgrading its status. */
    private suspend fun applyReceipt(messageId: String, remoteStatus: String) {
        val local = db.messageDao().getMessageById(messageId) ?: return
        val newStatus = when (remoteStatus.lowercase()) {
            "read"      -> MessageStatus.READ
            "delivered" -> MessageStatus.DELIVERED
            else        -> return
        }
        fun rank(s: MessageStatus) = when (s) {
            MessageStatus.SENDING -> 0
            MessageStatus.SENT -> 1
            MessageStatus.DELIVERED -> 2
            MessageStatus.READ -> 3
        }
        if (rank(newStatus) > rank(local.status)) {
            db.messageDao().updateStatus(messageId, newStatus)
        }
    }

    private suspend fun handleIncomingMessage(msg: FirebaseMessage) {
        // De-duplicate: if already saved locally, just ensure Firestore cleanup runs
        if (db.messageDao().getMessageById(msg.id) != null) {
            firebase.markMessageConsumed(msg.id)
            return
        }

        val myUid = currentUserId ?: ""

        // Drop messages from users I've blocked — consume the doc so it doesn't linger,
        // but never surface it locally or notify. Answered from the local blocked-list
        // cache: the reverse direction is irrelevant here (someone who blocked me isn't
        // sending me messages), so this costs zero Firestore reads per message.
        val blocked = runCatching { msg.senderId in firebase.myBlockedSet(myUid) }.getOrDefault(false)
        if (blocked) {
            firebase.markMessageConsumed(msg.id)
            return
        }

        // Known conversation → reuse the stored name instead of a Firestore profile
        // read per message. Only brand-new senders (or stale uid-as-name entries
        // written by older builds) cost a profile lookup.
        val senderName = db.conversationDao().getConversationWithUser(msg.senderId)
            ?.participantName?.takeIf { it != msg.senderId }
            ?: runCatching {
                firebase.getUserProfile(msg.senderId)?.get("displayName") as? String
            }.getOrNull() ?: msg.senderId

        val conv = getOrCreateConversation(msg.senderId, senderName)
        val dmKey = CryptoUtils.dmKey(msg.senderId, myUid)

        when (msg.type) {
            "voice" -> {
                val destDir = File(context.filesDir, "voice_notes").apply { mkdirs() }
                val destFile = File(destDir, "${msg.id}.m4a")
                if (msg.voiceBase64 != null) {
                    try {
                        destFile.writeBytes(decryptPayload(msg.voiceBase64, dmKey))
                    } catch (e: Exception) {
                        destFile.delete()
                        firebase.markMessageConsumed(msg.id)
                        return
                    }
                }
                db.messageDao().insert(
                    MessageEntity(
                        id = msg.id, conversationId = conv.id, senderId = msg.senderId,
                        recipientId = myUid, type = MessageType.VOICE,
                        voiceNotePath = destFile.absolutePath, voiceDurationMs = msg.voiceDurationMs,
                        status = MessageStatus.DELIVERED, timestamp = msg.timestamp
                    )
                )
                updateConversationLastMessage(conv.id, "🎤 Voice note", MessageType.VOICE, unread = true)
            }
            "image" -> {
                // Decrypt straight to disk — no base64 round-trip through the database.
                val imagePath = msg.imageBase64?.let {
                    runCatching { saveImageFile(msg.id, decryptPayload(it, dmKey)) }.getOrNull()
                }
                db.messageDao().insert(
                    MessageEntity(
                        id = msg.id, conversationId = conv.id, senderId = msg.senderId,
                        recipientId = myUid, type = MessageType.IMAGE,
                        imagePath = imagePath, status = MessageStatus.DELIVERED, timestamp = msg.timestamp
                    )
                )
                updateConversationLastMessage(conv.id, "📷 Photo", MessageType.IMAGE, unread = true)
            }
            else -> {
                val decryptedText = msg.text?.let { CryptoUtils.decrypt(it, dmKey) }
                db.messageDao().insert(
                    MessageEntity(
                        id = msg.id, conversationId = conv.id, senderId = msg.senderId,
                        recipientId = myUid, type = MessageType.TEXT,
                        text = decryptedText, status = MessageStatus.DELIVERED, timestamp = msg.timestamp,
                        replyToId = msg.replyToId,
                        replyToText = msg.replyToText?.let { CryptoUtils.decrypt(it, dmKey) },
                        replyToSender = msg.replyToSender
                    )
                )
                updateConversationLastMessage(conv.id, decryptedText ?: "", MessageType.TEXT, unread = true)
            }
        }
        firebase.markMessageConsumed(msg.id)
        // Don't notify for the conversation the user is looking at, or a muted one
        if (shouldNotify(conv.id)) {
            val preview = when (msg.type) {
                "voice" -> "🎤 Voice note"
                "image" -> "📷 Photo"
                // msg.text is the encrypted payload — decrypt for the preview
                else -> msg.text?.let { CryptoUtils.decrypt(it, dmKey) } ?: ""
            }
            NotificationHelper.showMessageNotification(context, senderName, preview)
        }
    }

    // ── Group listeners ───────────────────────────────────────────────────────

    fun startListeningForGroupMessages(scope: CoroutineScope, sinceTimestamp: Long = System.currentTimeMillis() - 7 * 24 * 60 * 60 * 1000L) {
        val uid = currentUserId ?: return
        val watchedGroupIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        // Watch the groups collection for membership changes — adds a message listener
        // for each new group the user joins, even after the service has started.
        val groupMembershipListener = firebase.listenForUserGroups(uid) { groupId ->
            if (watchedGroupIds.add(groupId)) {
                watchGroupMessages(groupId, scope, sinceTimestamp, watchedGroupIds, attempt = 0)
            }
        }
        groupListeners.add(groupMembershipListener)
    }

    /**
     * Registers a group's message listener, re-registering it if the listen is rejected.
     *
     * Firestore's local cache echoes a membership write (creating or joining a group)
     * immediately, so this listener can be registered before the server has committed
     * the membership the security rule checks. The listen then fails PERMISSION_DENIED —
     * and Firestore never retries a failed listen, so without this backoff the user
     * silently receives none of that group's messages until the app restarts.
     */
    private fun watchGroupMessages(
        groupId: String,
        scope: CoroutineScope,
        sinceTimestamp: Long,
        watchedGroupIds: MutableSet<String>,
        attempt: Int
    ) {
        var registration: ListenerRegistration? = null
        registration = firebase.listenForGroupMessages(
            groupId = groupId,
            sinceTimestamp = sinceTimestamp,
            onError = { e ->
                registration?.let { groupListeners.remove(it); it.remove() }
                watchedGroupIds.remove(groupId)
                if (attempt < MAX_GROUP_LISTEN_RETRIES) {
                    scope.launch {
                        // 2s, 4s, 8s, 16s, 32s — long enough to outlast a propagation race
                        delay(2000L shl attempt)
                        if (watchedGroupIds.add(groupId)) {
                            watchGroupMessages(groupId, scope, sinceTimestamp, watchedGroupIds, attempt + 1)
                        }
                    }
                }
            },
            onMessage = { data ->
                scope.launch(Dispatchers.IO) {
                    runCatching { handleIncomingGroupMessage(groupId, data) }
                }
            }
        )
        groupListeners.add(registration)
    }

    private suspend fun handleIncomingGroupMessage(groupId: String, data: Map<String, Any?>) {
        android.util.Log.d("GroupSysMsg", "handleIncoming group=$groupId type=${data["type"]} sender=${data["senderId"]}")
        val msgId = data["id"] as? String ?: return
        val senderId = data["senderId"] as? String ?: return
        val myUid = currentUserId ?: return
        if (senderId == myUid) return // own messages already saved locally when sent

        // De-duplicate
        if (db.messageDao().getMessageById(msgId) != null) return

        val senderName = data["senderName"] as? String ?: senderId
        val type = data["type"] as? String ?: "text"
        val timestamp = (data["timestamp"] as? Long) ?: System.currentTimeMillis()

        // Look up group name — cached after the first lookup so we don't spend a Firestore
        // read on every incoming group message (was an N+1 read against the free-tier quota).
        val groupName = groupNameCache[groupId] ?: runCatching {
            firebase.getGroup(groupId)?.get("name") as? String
        }.getOrNull()?.also { groupNameCache[groupId] = it } ?: groupId

        val conv = getOrCreateGroupConversation(groupId, groupName)
        val groupKey = CryptoUtils.groupKey(groupId)

        when (type) {
            "voice" -> {
                val base64 = data["voiceBase64"] as? String
                val durationMs = (data["voiceDurationMs"] as? Long) ?: 0L
                val destDir = File(context.filesDir, "voice_notes").apply { mkdirs() }
                val destFile = File(destDir, "$msgId.m4a")
                if (base64 != null) {
                    try {
                        destFile.writeBytes(decryptPayload(base64, groupKey))
                    } catch (e: Exception) {
                        destFile.delete()
                        return
                    }
                }
                db.messageDao().insert(
                    MessageEntity(
                        id = msgId, conversationId = conv.id, senderId = senderId,
                        recipientId = groupId, type = MessageType.VOICE,
                        voiceNotePath = destFile.absolutePath, voiceDurationMs = durationMs,
                        status = MessageStatus.DELIVERED, timestamp = timestamp,
                        senderName = senderName
                    )
                )
                updateConversationLastMessage(conv.id, "🎤 Voice note", MessageType.VOICE, unread = true)
                if (shouldNotify(conv.id))
                    NotificationHelper.showMessageNotification(context, groupName, "$senderName: 🎤 Voice note")
            }
            "image" -> {
                // Decrypt straight to disk — no base64 round-trip through the database.
                val imagePath = (data["imageBase64"] as? String)?.let {
                    runCatching { saveImageFile(msgId, decryptPayload(it, groupKey)) }.getOrNull()
                }
                db.messageDao().insert(
                    MessageEntity(
                        id = msgId, conversationId = conv.id, senderId = senderId,
                        recipientId = groupId, type = MessageType.IMAGE,
                        imagePath = imagePath, status = MessageStatus.DELIVERED, timestamp = timestamp,
                        senderName = senderName
                    )
                )
                updateConversationLastMessage(conv.id, "📷 Photo", MessageType.IMAGE, unread = true)
                if (shouldNotify(conv.id))
                    NotificationHelper.showMessageNotification(context, groupName, "$senderName: 📷 Photo")
            }
            "system" -> {
                // Group event notice ("X joined the group") — centered label, no sender bubble
                android.util.Log.d("GroupSysMsg", "RECEIVED system message on group $groupId, msgId=$msgId")
                val text = (data["text"] as? String)?.let { CryptoUtils.decrypt(it, groupKey) } ?: return
                db.messageDao().insert(
                    MessageEntity(
                        id = msgId, conversationId = conv.id, senderId = senderId,
                        recipientId = groupId, type = MessageType.SYSTEM,
                        text = text, status = MessageStatus.DELIVERED, timestamp = timestamp
                    )
                )
                updateConversationLastMessage(conv.id, text, MessageType.SYSTEM, unread = true)
                if (shouldNotify(conv.id))
                    NotificationHelper.showMessageNotification(context, groupName, text)
            }
            else -> {
                val text = (data["text"] as? String)?.let { CryptoUtils.decrypt(it, groupKey) } ?: ""
                db.messageDao().insert(
                    MessageEntity(
                        id = msgId, conversationId = conv.id, senderId = senderId,
                        recipientId = groupId, type = MessageType.TEXT,
                        text = text, status = MessageStatus.DELIVERED, timestamp = timestamp,
                        senderName = senderName,
                        replyToId = data["replyToId"] as? String,
                        replyToText = (data["replyToText"] as? String)
                            ?.let { CryptoUtils.decrypt(it, groupKey) },
                        replyToSender = data["replyToSender"] as? String
                    )
                )
                updateConversationLastMessage(conv.id, "$senderName: $text", MessageType.TEXT, unread = true)
                if (shouldNotify(conv.id))
                    NotificationHelper.showMessageNotification(context, groupName, "$senderName: $text")
            }
        }
    }

    suspend fun deleteConversation(conversationId: String) {
        val conv = db.conversationDao().getConversationById(conversationId) ?: return
        db.messageDao().deleteConversationMessages(conversationId)
        if (conv.isGroup && !conv.isLeftGroup) {
            // Verify still a member — treat PERMISSION_DENIED as having left
            val uid = currentUserId ?: ""
            val stillMember = try {
                firebase.isUserMember(conv.groupId ?: "", uid)
            } catch (_: Exception) {
                false
            }
            if (stillMember) {
                // Active group member: keep the entry so they remain in the group.
                db.conversationDao().update(
                    conv.copy(lastMessageText = null, lastMessageTimestamp = 0L, unreadCount = 0)
                )
                return
            }
        }
        // DM, left group, or no longer a member: fully remove the local entry.
        db.conversationDao().deleteById(conversationId)
    }

    /** Call when user leaves a group — clears messages and marks the entry as left. */
    suspend fun markGroupLeft(groupId: String) {
        val conv = db.conversationDao().getAllConversationsList()
            .find { it.isGroup && it.groupId == groupId } ?: return
        db.messageDao().deleteConversationMessages(conv.id)
        db.conversationDao().update(
            conv.copy(
                isLeftGroup = true,
                lastMessageText = "You left this group",
                lastMessageTimestamp = System.currentTimeMillis(),
                unreadCount = 0
            )
        )
    }

    suspend fun clearConversationMessages(conversationId: String) {
        db.messageDao().deleteConversationMessages(conversationId)
        val conv = db.conversationDao().getConversationById(conversationId) ?: return
        db.conversationDao().update(conv.copy(lastMessageText = null, lastMessageTimestamp = 0L, unreadCount = 0))
    }

    suspend fun markConversationRead(conversationId: String) {
        val myUid = currentUserId ?: ""
        val conv = db.conversationDao().getConversationById(conversationId)
        // Collect the received messages that are about to be marked read so we can send
        // read receipts. Group messages live in a different collection and have no per-user
        // receipts, so only 1:1 chats push read status back to the sender.
        val unreadReceivedIds =
            if (conv != null && !conv.isGroup) db.messageDao().getUnreadReceivedIds(conversationId, myUid)
            else emptyList()

        db.messageDao().markAllRead(conversationId)
        db.conversationDao().clearUnreadCount(conversationId)

        // Push all read receipts in a single batched round-trip instead of one write each.
        if (unreadReceivedIds.isNotEmpty()) {
            runCatching { firebase.updateMessageStatusBatch(unreadReceivedIds, "read") }
        }
    }

    fun stopListening() {
        messageListener?.remove()
        receiptListener?.remove()
        groupListeners.forEach { it.remove() }
        groupListeners.clear()
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Decrypts a binary payload (voice note / image) to raw bytes.
     *
     * Current format: bytes encrypted directly → decryptBytes returns the raw payload.
     * Legacy format: the payload was base64-encoded BEFORE encryption, so decryption
     * yields base64 ASCII text rather than binary — detect that and decode once more.
     */
    private fun decryptPayload(encoded: String, key: SecretKeySpec): ByteArray {
        val decrypted = CryptoUtils.decryptBytes(encoded, key)
        return if (looksLikeBase64Ascii(decrypted)) {
            try {
                android.util.Base64.decode(
                    String(decrypted, Charsets.ISO_8859_1), android.util.Base64.NO_WRAP
                )
            } catch (_: Exception) {
                decrypted
            }
        } else decrypted
    }

    private fun looksLikeBase64Ascii(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        // Real media payloads (JPEG: 0xFF 0xD8, M4A: leading 0x00) fail this check
        // at the first byte; base64 text passes for the whole sampled prefix.
        for (i in 0 until minOf(bytes.size, 64)) {
            val b = bytes[i].toInt() and 0xFF
            val ok = (b in 65..90) || (b in 97..122) || (b in 48..57) ||
                    b == 43 || b == 47 || b == 61
            if (!ok) return false
        }
        return true
    }

    /** My display name for push notifications — one Firestore read per process, then cached. */
    private suspend fun myDisplayName(): String {
        cachedMyName?.let { return it }
        val uid = currentUserId ?: return "Someone"
        val name = runCatching {
            firebase.getUserProfile(uid)?.get("displayName") as? String
        }.getOrNull()
        if (name != null) cachedMyName = name
        return name ?: "Someone"
    }

    /**
     * Wakes the recipient's phone via the push relay. Content stays out of the push —
     * only the sender's name and a generic preview travel through it; the device
     * fetches the actual (encrypted) message from Firestore as usual.
     */
    private fun pushNotifyDm(recipientId: String, preview: String) {
        notifyScope.launch {
            runCatching { firebase.notifyRecipient(recipientId, myDisplayName(), preview) }
        }
    }

    /** Push-notifies every other member of a group. One group read + one relay call per member. */
    private fun pushNotifyGroup(groupId: String, senderName: String, preview: String) {
        notifyScope.launch {
            runCatching {
                val data = firebase.getGroup(groupId) ?: return@launch
                val groupName = data["name"] as? String ?: "Group"
                @Suppress("UNCHECKED_CAST")
                val members = data["members"] as? List<String> ?: return@launch
                val me = currentUserId
                members.filter { it != me }.forEach { uid ->
                    runCatching { firebase.notifyRecipient(uid, groupName, "$senderName: $preview") }
                }
            }
        }
    }

    /**
     * A notification is only raised when the user isn't already looking at that chat
     * and hasn't muted it. Muting is stored locally, so it costs nothing and works
     * even for chats whose messages arrive while the app is closed.
     */
    private suspend fun shouldNotify(conversationId: String): Boolean =
        conversationId != ActiveChat.conversationId &&
            db.conversationDao().isMuted(conversationId) != true

    private suspend fun updateConversationLastMessage(
        conversationId: String, text: String, type: MessageType, unread: Boolean = false
    ) {
        val conv = db.conversationDao().getConversationById(conversationId) ?: return
        db.conversationDao().update(
            conv.copy(
                lastMessageText = text,
                lastMessageType = type,
                lastMessageTimestamp = System.currentTimeMillis(),
                unreadCount = if (unread) conv.unreadCount + 1 else conv.unreadCount,
                updatedAt = System.currentTimeMillis()
            )
        )
    }
}
