package com.dar_hav_projects.messenger.db

import com.dar_hav_projects.messenger.domens.models.Message
import kotlinx.coroutines.flow.Flow

class MessagesRepoImpl(
    private val dao: MessagesDAO
): MessagesRepository {
    override fun getAllChatSettings(): Flow<List<ChatLocalSettings>> = dao.getAllChatSettings()

    override suspend fun saveChatSettings(settings: ChatLocalSettings) {
        dao.saveChatSettings(settings)
    }

}
