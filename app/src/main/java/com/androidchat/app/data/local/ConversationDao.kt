package com.androidchat.app.data.local

import androidx.lifecycle.LiveData
import androidx.room.*
import com.androidchat.app.data.local.entities.ConversationEntity

@Dao
interface ConversationDao {

    // Pinned chats sort to the top, then most-recent first.
    @Query("SELECT * FROM conversations ORDER BY isPinned DESC, updatedAt DESC")
    fun getAllConversations(): LiveData<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE isGroup = 0 ORDER BY isPinned DESC, updatedAt DESC")
    fun getDMConversations(): LiveData<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE isGroup = 1 ORDER BY isPinned DESC, updatedAt DESC")
    fun getGroupConversations(): LiveData<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun getConversationById(id: String): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE participantId = :userId AND isGroup = 0")
    suspend fun getConversationWithUser(userId: String): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE groupId = :groupId AND isGroup = 1")
    suspend fun getGroupConversation(groupId: String): ConversationEntity?

    @Query("SELECT * FROM conversations")
    suspend fun getAllConversationsList(): List<ConversationEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(conversation: ConversationEntity)

    @Update
    suspend fun update(conversation: ConversationEntity)

    @Query("UPDATE conversations SET unreadCount = 0 WHERE id = :id")
    suspend fun clearUnreadCount(id: String)

    @Query("UPDATE conversations SET isPinned = :pinned WHERE id = :id")
    suspend fun setPinned(id: String, pinned: Boolean)

    @Query("UPDATE conversations SET isMuted = :muted WHERE id = :id")
    suspend fun setMuted(id: String, muted: Boolean)

    @Query("SELECT isMuted FROM conversations WHERE id = :id")
    suspend fun isMuted(id: String): Boolean?

    @Delete
    suspend fun delete(conversation: ConversationEntity)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun deleteById(id: String)
}
