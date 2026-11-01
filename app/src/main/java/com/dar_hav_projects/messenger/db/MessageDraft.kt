package com.dar_hav_projects.messenger.db

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "message_drafts")
data class MessageDraft(
    @PrimaryKey val chatId: String,
    val content: String,
    val updatedAt: Long
)
