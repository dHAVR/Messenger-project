package com.dar_hav_projects.messenger.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.ColumnInfo

@Entity(
    tableName = "messages",
    indices = [Index(value = ["remoteMessageId"], unique = true)]
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true)
    val messageId: Int? = null,
    val remoteMessageId: String? = null,
    val chatId: String,
    val senderId: String,
    val content: String,
    val timestamp: Long,
    val isRead: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    val isHidden: Boolean = false
)



