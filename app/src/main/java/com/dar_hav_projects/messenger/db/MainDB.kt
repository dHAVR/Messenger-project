package com.dar_hav_projects.messenger.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [MessageEntity::class, ChatLocalSettings::class, MessageDraft::class],
    version = 3
)
abstract class MainDb: RoomDatabase() {
    abstract val listItemDao: MessagesDAO

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE messages ADD COLUMN remoteMessageId TEXT")
                database.execSQL(
                    "ALTER TABLE messages ADD COLUMN isHidden INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_messages_remoteMessageId " +
                        "ON messages(remoteMessageId)"
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS chat_local_settings (" +
                        "chatId TEXT NOT NULL, isPinned INTEGER NOT NULL, " +
                        "isArchived INTEGER NOT NULL, PRIMARY KEY(chatId))"
                )
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS message_drafts (" +
                        "chatId TEXT NOT NULL, content TEXT NOT NULL, updatedAt INTEGER NOT NULL, " +
                        "PRIMARY KEY(chatId))"
                )
            }
        }
    }
}
