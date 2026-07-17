package com.androidchat.app.data.local

import androidx.lifecycle.LiveData
import androidx.room.*
import com.androidchat.app.data.local.entities.MessageEntity
import com.androidchat.app.data.local.entities.MessageStatus

@Dao
interface MessageDao {

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY timestamp ASC")
    fun getMessagesForConversation(conversationId: String): LiveData<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun getMessageById(id: String): MessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: MessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(messages: List<MessageEntity>)

    @Update
    suspend fun update(message: MessageEntity)

    @Query("UPDATE messages SET status = :status WHERE id = :id")
    suspend fun updateStatus(id: String, status: MessageStatus)

    @Query("UPDATE messages SET isRead = 1 WHERE conversationId = :conversationId AND isRead = 0")
    suspend fun markAllRead(conversationId: String)

    /** IDs of not-yet-read messages received from other users — used to send read receipts. */
    @Query("SELECT id FROM messages WHERE conversationId = :conversationId AND senderId != :myUid AND isRead = 0")
    suspend fun getUnreadReceivedIds(conversationId: String, myUid: String): List<String>

    /**
     * Full-text-ish search across every stored message. Runs entirely on-device against
     * the local Room copy — no Firestore reads, so searching costs nothing.
     * SYSTEM notices are excluded; they aren't things a user is looking for.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE type = 'TEXT' AND text LIKE '%' || :query || '%'
        ORDER BY timestamp DESC
        LIMIT 200
        """
    )
    suspend fun searchMessages(query: String): List<MessageEntity>

    /** Same search, scoped to one conversation. */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversationId = :conversationId
          AND type = 'TEXT' AND text LIKE '%' || :query || '%'
        ORDER BY timestamp DESC
        LIMIT 200
        """
    )
    suspend fun searchMessagesInConversation(conversationId: String, query: String): List<MessageEntity>

    @Delete
    suspend fun delete(message: MessageEntity)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    suspend fun deleteConversationMessages(conversationId: String)
}
