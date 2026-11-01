package com.dar_hav_projects.messenger.db

import com.dar_hav_projects.messenger.domens.models.Message
import kotlinx.coroutines.flow.Flow

interface MessagesRepository {
    fun getAllChatSettings(): Flow<List<ChatLocalSettings>>
    suspend fun saveChatSettings(settings: ChatLocalSettings)
}
