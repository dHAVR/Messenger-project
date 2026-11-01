package com.dar_hav_projects.messenger.db

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "chat_local_settings")
data class ChatLocalSettings(
    @PrimaryKey val chatId: String,
    val isPinned: Boolean = false,
    val isArchived: Boolean = false
)
