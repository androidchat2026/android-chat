package com.androidchat.app.data.remote

import android.util.Base64
import com.androidchat.app.utils.CryptoUtils
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import kotlinx.coroutines.tasks.await
import java.io.File

/**
 * All Firebase interactions — free Spark tier only, no Storage required.
 *
 * Text messages  → Firestore /messages/{id}, consumed=true after receipt, deleted by cron.
 * Voice notes    → base64-encoded in the same Firestore document (≤ 50 s recording enforced
 *                  in UI → ≤ ~960 KB base64 → safely under Firestore 1 MB document limit).
 *                  Bytes decoded and written to device on receipt; Firestore doc marked consumed.
 * Cleanup        → GitHub Actions cron (firebase-cleanup.yml) deletes consumed/stale docs daily.
 */
class FirebaseRepository {

    companion object {
        /**
         * Process-wide cache of the signed-in user's blocked list. Checking "did I block
         * this sender" used to cost 2 Firestore reads on EVERY incoming message, which
         * scaled the free-tier read quota with message volume. The list is tiny and only
         * changes through this app, so it is fetched once and kept in sync locally.
         */
        @Volatile private var blockedCache: MutableSet<String>? = null
        @Volatile private var blockedCacheUid: String? = null
    }

    private val auth = FirebaseAuth.getInstance()
    private val db = FirebaseFirestore.getInstance()

    val currentUserId get() = auth.currentUser?.uid

    // ── Auth ─────────────────────────────────────────────────────────────────

    suspend fun signIn(email: String, password: String) =
        auth.signInWithEmailAndPassword(email, password).await()

    suspend fun register(email: String, password: String) =
        auth.createUserWithEmailAndPassword(email, password).await()

    fun signOut() {
        blockedCache = null
        blockedCacheUid = null
        auth.signOut()
    }

    // ── User presence ─────────────────────────────────────────────────────────

    suspend fun updateUserProfile(uid: String, name: String, fcmToken: String) {
        // Use merge so avatarBase64 and other fields are not wiped on token refresh.
        // fcmToken is deliberately NOT stored: the legacy FCM push path was removed, so
        // it is dead data, and every signed-in user can read this document.
        db.collection("users").document(uid).set(
            mapOf(
                "uid" to uid,
                "displayName" to name,
                "updatedAt" to System.currentTimeMillis()
            ),
            com.google.firebase.firestore.SetOptions.merge()
        ).await()
    }

    suspend fun updateAvatar(uid: String, avatarBase64: String) {
        db.collection("users").document(uid)
            .update("avatarBase64", avatarBase64).await()
    }

    suspend fun getAvatar(uid: String): String? =
        db.collection("users").document(uid).get().await().getString("avatarBase64")

    suspend fun setOnlineStatus(uid: String, online: Boolean) {
        db.collection("users").document(uid)
            .update("isOnline", online, "lastSeen", System.currentTimeMillis())
            .await()
    }

    suspend fun getUserProfile(uid: String): Map<String, Any>? =
        db.collection("users").document(uid).get().await().data

    /**
     * Finds a user by exact email without emails being publicly readable.
     *
     * Looks up the SHA-256 hash of the address. Falls back to the legacy plaintext
     * "email" field so accounts created before the change stay findable until the
     * cleanup job backfills their emailHash.
     */
    suspend fun searchUserByEmail(email: String): Map<String, Any>? {
        val byHash = db.collection("users")
            .whereEqualTo("emailHash", CryptoUtils.emailHash(email))
            .limit(1)
            .get().await()
            .documents.firstOrNull()?.data
        if (byHash != null) return byHash

        return db.collection("users")
            .whereEqualTo("email", email.trim().lowercase())
            .limit(1)
            .get().await()
            .documents.firstOrNull()?.data
    }

    suspend fun searchUserByUsername(username: String): Map<String, Any>? =
        db.collection("users")
            .whereEqualTo("username", username.lowercase())
            .limit(1)
            .get().await()
            .documents.firstOrNull()?.data

    /** Search by email or @username — returns the first match found. */
    suspend fun searchUser(query: String): Map<String, Any>? =
        if (query.contains("@") && query.contains("."))
            searchUserByEmail(query)
        else
            searchUserByUsername(query.removePrefix("@"))

    // ── Sending messages ──────────────────────────────────────────────────────

    suspend fun sendTextMessage(message: FirebaseMessage) {
        val key = CryptoUtils.dmKey(message.senderId, message.recipientId)
        // The quoted preview is message content too — encrypt it with the same key.
        val encrypted = message.copy(
            text = message.text?.let { CryptoUtils.encrypt(it, key) },
            replyToText = message.replyToText?.let { CryptoUtils.encrypt(it, key) }
        )
        db.collection("messages").document(message.id).set(encrypted).await()
    }

    /**
     * Encodes the voice file as base64 and stores it inline in a Firestore document.
     * No Firebase Storage needed — works entirely on the free Spark plan.
     *
     * Caller must enforce max 50-second recording to stay under Firestore's 1 MB limit.
     */
    suspend fun sendVoiceMessage(
        messageId: String,
        localFile: File,
        recipientId: String,
        durationMs: Long
    ) {
        val myUid = currentUserId ?: ""
        val bytes = localFile.readBytes()
        val key = CryptoUtils.dmKey(myUid, recipientId)
        // Encrypt raw bytes in one pass: ~1.33x size instead of 1.78x, keeping
        // a max-length (50 s) voice note safely under Firestore's 1 MB doc limit.
        val encryptedBase64 = CryptoUtils.encryptBytes(bytes, key)

        val message = FirebaseMessage(
            id = messageId,
            senderId = myUid,
            recipientId = recipientId,
            type = "voice",
            voiceBase64 = encryptedBase64,
            voiceDurationMs = durationMs,
            timestamp = System.currentTimeMillis()
        )
        db.collection("messages").document(messageId).set(message).await()
    }

    suspend fun sendImageMessage(messageId: String, imageBase64: String, recipientId: String) {
        val myUid = currentUserId ?: ""
        val key = CryptoUtils.dmKey(myUid, recipientId)
        // Decode to raw JPEG bytes and encrypt once — the previous
        // base64→encrypt→base64 pipeline inflated a 700 KB photo past the 1 MB
        // Firestore limit, making large photos fail to send.
        val encrypted = CryptoUtils.encryptBytes(Base64.decode(imageBase64, Base64.NO_WRAP), key)
        val message = mapOf(
            "id" to messageId,
            "senderId" to myUid,
            "recipientId" to recipientId,
            "type" to "image",
            "imageBase64" to encrypted,
            "timestamp" to System.currentTimeMillis(),
            "consumed" to false
        )
        db.collection("messages").document(messageId).set(message).await()
    }

    suspend fun sendGroupImageMessage(groupId: String, messageId: String, senderName: String, imageBase64: String) {
        val key = CryptoUtils.groupKey(groupId)
        val encrypted = CryptoUtils.encryptBytes(Base64.decode(imageBase64, Base64.NO_WRAP), key)
        val data = mapOf(
            "id" to messageId,
            "groupId" to groupId,
            "senderId" to (currentUserId ?: ""),
            "senderName" to senderName,
            "type" to "image",
            "imageBase64" to encrypted,
            "timestamp" to System.currentTimeMillis()
        )
        db.collection("groupMessages").document(groupId)
            .collection("messages").document(messageId).set(data).await()
    }

    // ── Receiving messages ────────────────────────────────────────────────────

    fun listenForIncomingMessages(
        userId: String,
        onMessage: (FirebaseMessage) -> Unit
    ): ListenerRegistration {
        return db.collection("messages")
            .whereEqualTo("recipientId", userId)
            .whereEqualTo("consumed", false)
            .orderBy("timestamp", Query.Direction.ASCENDING)
            .addSnapshotListener { snapshot, _ ->
                snapshot?.documentChanges?.forEach { change ->
                    // Only process newly arrived documents — ignore MODIFIED (e.g. after we mark
                    // consumed) and REMOVED, otherwise we'd re-process every message we consume.
                    if (change.type != com.google.firebase.firestore.DocumentChange.Type.ADDED) return@forEach
                    val msg = change.document.toObject(FirebaseMessage::class.java)
                    if (!msg.consumed) onMessage(msg)
                }
            }
    }

    /**
     * Decodes a base64 voice note from Firestore and writes it to [destFile].
     * Called immediately on receipt — no network download required beyond Firestore.
     */
    fun decodeVoiceNote(base64: String, destFile: File) {
        val bytes = Base64.decode(base64, Base64.NO_WRAP)
        destFile.writeBytes(bytes)
    }

    // ── Groups ────────────────────────────────────────────────────────────────

    suspend fun createGroup(groupId: String, name: String, memberUids: List<String>, memberNames: Map<String, String>) {
        val data = mapOf(
            "id" to groupId,
            "name" to name,
            "createdBy" to (currentUserId ?: ""),
            "members" to memberUids,
            "memberNames" to memberNames,
            "createdAt" to System.currentTimeMillis()
        )
        // Only write the group document itself — membership is derived by querying groups
        // where the members array contains the user's UID, avoiding cross-user doc writes.
        db.collection("groups").document(groupId).set(data).await()
    }

    suspend fun getGroup(groupId: String): Map<String, Any>? =
        db.collection("groups").document(groupId).get().await().data

    suspend fun sendGroupMessage(groupId: String, messageId: String, senderName: String, type: String,
                                  text: String?, voiceBase64: String?, voiceDurationMs: Long,
                                  replyToId: String? = null, replyToText: String? = null,
                                  replyToSender: String? = null) {
        val key = CryptoUtils.groupKey(groupId)
        val data = mutableMapOf<String, Any?>(
            "id" to messageId,
            "groupId" to groupId,
            "senderId" to (currentUserId ?: ""),
            "senderName" to senderName,
            "type" to type,
            "text" to text?.let { CryptoUtils.encrypt(it, key) },
            "voiceBase64" to voiceBase64?.let {
                CryptoUtils.encryptBytes(Base64.decode(it, Base64.NO_WRAP), key)
            },
            "voiceDurationMs" to voiceDurationMs,
            "replyToId" to replyToId,
            // The quoted preview is message content too — encrypt it with the same key.
            "replyToText" to replyToText?.let { CryptoUtils.encrypt(it, key) },
            "replyToSender" to replyToSender,
            "timestamp" to System.currentTimeMillis()
        )
        db.collection("groupMessages").document(groupId)
            .collection("messages").document(messageId).set(data).await()
    }

    /**
     * Listens for new messages in a group.
     *
     * [onError] must be handled by the caller: Firestore does NOT retry a listen that
     * fails, so a single error (typically PERMISSION_DENIED, when the server hasn't yet
     * committed the membership that this listen depends on) permanently kills the
     * listener and the user silently stops receiving that group's messages.
     */
    fun listenForGroupMessages(
        groupId: String,
        sinceTimestamp: Long,
        onError: (Exception) -> Unit = {},
        onMessage: (Map<String, Any?>) -> Unit
    ): ListenerRegistration {
        return db.collection("groupMessages").document(groupId)
            .collection("messages")
            .whereGreaterThan("timestamp", sinceTimestamp)
            .orderBy("timestamp", Query.Direction.ASCENDING)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    onError(error)
                    return@addSnapshotListener
                }
                snapshot?.documentChanges?.forEach { change ->
                    if (change.type == com.google.firebase.firestore.DocumentChange.Type.ADDED) {
                        onMessage(change.document.data)
                    }
                }
            }
    }

    suspend fun getUserGroups(uid: String): List<String> {
        return db.collection("groups")
            .whereArrayContains("members", uid)
            .get().await()
            .documents.mapNotNull { it.id }
    }

    /** Live listener — fires once per group the user is a member of, including newly joined groups. */
    fun listenForUserGroups(uid: String, onGroup: (groupId: String) -> Unit): ListenerRegistration {
        return db.collection("groups")
            .whereArrayContains("members", uid)
            .addSnapshotListener { snapshot, _ ->
                snapshot?.documentChanges?.forEach { change ->
                    if (change.type == com.google.firebase.firestore.DocumentChange.Type.ADDED) {
                        onGroup(change.document.id)
                    }
                }
            }
    }

    suspend fun getFcmToken(uid: String): String? =
        db.collection("users").document(uid).get().await().getString("fcmToken")

    // ── Push relay ────────────────────────────────────────────────────────────

    /**
     * Stores this device's FCM token in the user's PRIVATE subcollection — readable
     * only by the owner (and the push relay, which uses admin credentials). Never
     * store it on the public user document: every signed-in user can read that.
     */
    suspend fun saveFcmToken(uid: String, token: String) {
        db.collection("users").document(uid)
            .collection("private").document("fcm")
            .set(mapOf("token" to token, "updatedAt" to System.currentTimeMillis())).await()
    }

    /**
     * Asks the Cloudflare relay to send a push notification to [recipientUid].
     * Authenticated with the sender's Firebase ID token; the relay rejects anyone
     * who isn't a signed-in user of this project. Failures are the caller's to
     * swallow — a missed push must never fail the message send itself.
     */
    suspend fun notifyRecipient(recipientUid: String, senderName: String, preview: String) {
        val idToken = auth.currentUser?.getIdToken(false)?.await()?.token ?: return
        val conn = java.net.URL(com.androidchat.app.utils.Constants.PUSH_RELAY_URL)
            .openConnection() as java.net.HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $idToken")
            val body = org.json.JSONObject()
                .put("recipientUid", recipientUid)
                .put("senderName", senderName)
                .put("preview", preview)
                .toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            conn.responseCode // force the request; response body is irrelevant
        } finally {
            conn.disconnect()
        }
    }

    // ── All users (People directory) ──────────────────────────────────────────

    /**
     * Users for the People directory / member pickers.
     *
     * Capped: this previously read EVERY user document on each call, so the cost grew
     * with the user base and could exhaust the free tier's daily read quota from a few
     * taps. Past this cap, users are found via [searchUser] (exact @username or email)
     * rather than by scrolling the list.
     *
     * Cap is 30 (was 200): each returned doc carries a base64 avatar, so one directory
     * open at 200 users downloaded megabytes — the single largest drain on the free
     * tier's monthly network egress. 30 keeps the screen useful as a "recent people"
     * list while cutting that cost ~7x; anyone else is reachable via exact search.
     */
    suspend fun getAllUsers(limit: Long = 30): List<Map<String, Any>> {
        val myUid = currentUserId ?: return emptyList()
        return db.collection("users")
            .orderBy("displayName")
            .limit(limit)
            .get().await()
            .documents.mapNotNull { it.data }
            .filter { (it["uid"] as? String) != myUid }
    }

    // ── Group Invitations ─────────────────────────────────────────────────────

    suspend fun sendGroupInvitations(groupId: String, groupName: String, memberUids: List<String>, inviterName: String) {
        val myUid = currentUserId ?: return
        memberUids.filter { it != myUid }.forEach { uid ->
            val invite = mapOf(
                "groupId" to groupId,
                "groupName" to groupName,
                "invitedBy" to myUid,
                "invitedByName" to inviterName,
                "createdAt" to System.currentTimeMillis()
            )
            db.collection("invitations").document(uid)
                .collection("pending").document(groupId).set(invite).await()
        }
    }

    fun listenForInvitations(uid: String, onInvite: (Map<String, Any>) -> Unit): ListenerRegistration {
        return db.collection("invitations").document(uid)
            .collection("pending")
            .addSnapshotListener { snapshot, _ ->
                snapshot?.documentChanges?.forEach { change ->
                    if (change.type == com.google.firebase.firestore.DocumentChange.Type.ADDED) {
                        onInvite(change.document.data)
                    }
                }
            }
    }

    suspend fun acceptInvitation(uid: String, groupId: String) {
        // Actually join the group — add self to the members array so message listeners
        // fire and membership checks pass. Then clear the pending invitation.
        db.collection("groups").document(groupId)
            .update("members", com.google.firebase.firestore.FieldValue.arrayUnion(uid)).await()
        db.collection("invitations").document(uid)
            .collection("pending").document(groupId).delete().await()
        postGroupSystemMessage(groupId, "${displayNameOf(uid)} joined the group")
    }

    suspend fun declineInvitation(uid: String, groupId: String) {
        // Invitee is not a member until they accept, so only the invitation is removed.
        db.collection("invitations").document(uid)
            .collection("pending").document(groupId).delete().await()
    }

    suspend fun leaveGroup(uid: String, groupId: String) {
        // Post the notice BEFORE removing self — security rules only let members write.
        postGroupSystemMessage(groupId, "${displayNameOf(uid)} left the group")
        db.collection("groups").document(groupId)
            .update("members", com.google.firebase.firestore.FieldValue.arrayRemove(uid)).await()
    }

    private suspend fun displayNameOf(uid: String): String =
        runCatching { getUserProfile(uid)?.get("displayName") as? String }
            .getOrNull() ?: "A member"

    /**
     * Writes a group event notice ("X joined the group") into the group's message
     * stream so every member sees it in the chat. Failures are swallowed — a missing
     * notice must never block the join/leave action itself.
     */
    private suspend fun postGroupSystemMessage(groupId: String, text: String) {
        try {
            val messageId = java.util.UUID.randomUUID().toString()
            val key = CryptoUtils.groupKey(groupId)
            val data = mapOf(
                "id" to messageId,
                "groupId" to groupId,
                "senderId" to (currentUserId ?: ""),
                "senderName" to "",
                "type" to "system",
                "text" to CryptoUtils.encrypt(text, key),
                "timestamp" to System.currentTimeMillis()
            )
            db.collection("groupMessages").document(groupId)
                .collection("messages").document(messageId).set(data).await()
            android.util.Log.d("GroupSysMsg", "Posted system message to $groupId: $text")
        } catch (e: Exception) {
            android.util.Log.e("GroupSysMsg", "FAILED to post system message to $groupId: ${e.message}", e)
        }
    }

    suspend fun deleteGroup(groupId: String) {
        db.collection("groups").document(groupId).delete().await()
    }

    /** Add a single member by sending them an invitation. */
    suspend fun addMemberToGroup(groupId: String, groupName: String, targetUid: String, inviterName: String) {
        val myUid = currentUserId ?: return
        val invite = mapOf(
            "groupId" to groupId,
            "groupName" to groupName,
            "invitedBy" to myUid,
            "invitedByName" to inviterName,
            "createdAt" to System.currentTimeMillis()
        )
        db.collection("invitations").document(targetUid)
            .collection("pending").document(groupId).set(invite).await()
    }

    suspend fun blockUser(myUid: String, blockedUid: String) {
        db.collection("users").document(myUid)
            .collection("blocked").document(blockedUid)
            .set(mapOf("blockedAt" to System.currentTimeMillis(), "uid" to blockedUid)).await()
        if (blockedCacheUid == myUid) blockedCache?.add(blockedUid)
    }

    suspend fun unblockUser(myUid: String, blockedUid: String) {
        db.collection("users").document(myUid)
            .collection("blocked").document(blockedUid).delete().await()
        if (blockedCacheUid == myUid) blockedCache?.remove(blockedUid)
    }

    /**
     * The set of uids I have blocked — fetched from Firestore once per process, then
     * answered from memory. All mutations go through [blockUser]/[unblockUser], which
     * keep the cache in sync, so incoming-message checks cost zero Firestore reads.
     */
    suspend fun myBlockedSet(myUid: String): Set<String> {
        blockedCache?.let { if (blockedCacheUid == myUid) return it }
        val set = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        db.collection("users").document(myUid).collection("blocked").get().await()
            .documents.forEach { doc -> set.add(doc.getString("uid") ?: doc.id) }
        blockedCache = set
        blockedCacheUid = myUid
        return set
    }

    suspend fun getBlockedUsers(myUid: String): List<Map<String, Any>> {
        val blocked = db.collection("users").document(myUid)
            .collection("blocked").get().await()
        return blocked.documents.mapNotNull { doc ->
            val uid = doc.getString("uid") ?: return@mapNotNull null
            getUserProfile(uid)
        }
    }

    /** Returns true if myUid has blocked targetUid, or targetUid has blocked myUid. */
    suspend fun isBlocked(myUid: String, targetUid: String): Boolean {
        // My own direction is answered from the local cache (no read); only the
        // "have they blocked me" direction still needs a Firestore lookup.
        val iBlockedThem = targetUid in myBlockedSet(myUid)
        if (iBlockedThem) return true
        return db.collection("users").document(targetUid)
            .collection("blocked").document(myUid).get().await().exists()
    }

    suspend fun isUserMember(groupId: String, uid: String): Boolean {
        val data = db.collection("groups").document(groupId).get().await().data ?: return false
        @Suppress("UNCHECKED_CAST")
        val members = data["members"] as? List<String> ?: return false
        return uid in members
    }

    suspend fun reportUser(reporterUid: String, reportedUid: String, reason: String) {
        val reportId = java.util.UUID.randomUUID().toString()
        db.collection("reports").document(reportId).set(
            mapOf(
                "reporterId" to reporterUid,
                "reportedUid" to reportedUid,
                "reason" to reason,
                "createdAt" to System.currentTimeMillis()
            )
        ).await()
    }

    suspend fun isGroupAdmin(groupId: String, uid: String): Boolean {
        val data = db.collection("groups").document(groupId).get().await().data ?: return false
        return (data["createdBy"] as? String) == uid
    }

    suspend fun getGroupMembers(groupId: String): List<Map<String, Any>> {
        val groupData = db.collection("groups").document(groupId).get().await().data ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        val memberUids = groupData["members"] as? List<String> ?: return emptyList()
        return memberUids.mapNotNull { uid ->
            db.collection("users").document(uid).get().await().data
        }
    }

    /** Mark document consumed so the cleanup cron can remove it. Also records delivery. */
    suspend fun markMessageConsumed(messageId: String) {
        db.collection("messages").document(messageId)
            .update(
                "consumed", true,
                "consumedAt", System.currentTimeMillis(),
                "status", "delivered",  // sender sees the double (delivered) tick
                "voiceBase64", null     // clear the payload to free Firestore quota immediately
            )
            .await()
    }

    /**
     * Listens for status changes on messages the current user has SENT, so their local copies
     * can be updated to delivered/read. The recipient writes the "status" field; this surfaces
     * it back to the sender for the tick indicator.
     *
     * Scoped to consumed (= delivered) docs only: a receipt can only exist on a consumed
     * message, the cleanup cron deletes consumed docs after 24 h (bounding the initial
     * snapshot), and equality-only filters need no composite index.
     */
    fun listenForSentMessageReceipts(
        userId: String,
        onReceipt: (messageId: String, status: String) -> Unit
    ): ListenerRegistration {
        return db.collection("messages")
            .whereEqualTo("senderId", userId)
            .whereEqualTo("consumed", true)
            .addSnapshotListener { snapshot, _ ->
                snapshot?.documentChanges?.forEach { change ->
                    val status = change.document.getString("status") ?: return@forEach
                    onReceipt(change.document.id, status)
                }
            }
    }

    suspend fun updateMessageStatus(messageId: String, status: String) {
        db.collection("messages").document(messageId)
            .update("status", status)
            .await()
    }

    /**
     * Push a read/delivered status to many messages in one network round-trip.
     * Replaces the previous one-write-per-message loop when a chat with N unread
     * messages is opened. Firestore batches cap at 500 writes, so chunk to be safe.
     */
    suspend fun updateMessageStatusBatch(messageIds: List<String>, status: String) {
        messageIds.chunked(450).forEach { chunk ->
            val batch = db.batch()
            chunk.forEach { id ->
                batch.update(db.collection("messages").document(id), "status", status)
            }
            batch.commit().await()
        }
    }

    // ── Account deletion (Google Play requirement) ─────────────────────────────

    /**
     * Permanently deletes the signed-in user's account and personal data:
     * their profile document, their blocked-list subcollection, and their Firebase
     * Auth credential. Message docs are transient and purged by the cleanup cron.
     *
     * Throws FirebaseAuthRecentLoginRequiredException if the last sign-in is too old —
     * the caller must ask the user to re-authenticate and try again.
     */
    suspend fun deleteAccount() {
        val user = auth.currentUser ?: throw IllegalStateException("Not signed in")
        val uid = user.uid

        // Remove blocked-list subcollection docs (client can't delete a subcollection in one call)
        runCatching {
            val blocked = db.collection("users").document(uid).collection("blocked").get().await()
            for (doc in blocked.documents) doc.reference.delete().await()
        }
        // Remove the profile document
        runCatching { db.collection("users").document(uid).delete().await() }
        // Finally delete the auth credential — this is the step that may require recent login
        user.delete().await()
    }
}
