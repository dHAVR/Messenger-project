package com.dar_hav_projects.messenger.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dar_hav_projects.messenger.domens.models.Message
import kotlinx.coroutines.flow.Flow


@Dao
interface MessagesDAO {

    @Query("DELETE FROM messages")
    suspend fun clearLegacyMessages()

    @Query("DELETE FROM message_drafts")
    suspend fun clearLegacyDrafts()

    @androidx.room.Transaction
    suspend fun clearLegacyHistory() {
        clearLegacyMessages()
        clearLegacyDrafts()
    }

    @Query("SELECT * FROM chat_local_settings")
    fun getAllChatSettings(): Flow<List<ChatLocalSettings>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveChatSettings(settings: ChatLocalSettings)

}
