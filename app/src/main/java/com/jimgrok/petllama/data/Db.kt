package com.jimgrok.petllama.data

import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

object Db {
    private lateinit var db: PetLlamaDatabase

    /**
     * Keeps llama servers and chats that already exist on the phone.
     * Adds the MCP server table and the tool columns on messages.
     */
    private val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `mcp_servers` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `name` TEXT NOT NULL,
                    `url` TEXT NOT NULL,
                    `bearerToken` TEXT NOT NULL,
                    `headersJson` TEXT NOT NULL,
                    `enabled` INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `toolName` TEXT")
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `toolArgs` TEXT")
        }
    }

    private val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `reasoning` TEXT")
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `toolError` INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** Optional context size on a server. Null keeps auto-detect. Existing rows stay. */
    private val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `servers` ADD COLUMN `contextLength` INTEGER")
        }
    }

    /** Marks which messages Compact hid from the model, and which row is the summary. */
    private val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `omittedFromModel` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `isSummary` INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** Last context count, so reopening a chat can show the meter and auto-compact. */
    private val MIGRATION_5_6 = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `conversations` ADD COLUMN `usedTokens` INTEGER")
        }
    }

    fun init(context: Context) {
        if (this::db.isInitialized) return
        db = Room.databaseBuilder(context, PetLlamaDatabase::class.java, "petllama.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
            .fallbackToDestructiveMigration()
            .build()
    }

    val servers: ServerDao get() = db.serverDao()
    val conversations: ConversationDao get() = db.conversationDao()
    val mcp: McpServerDao get() = db.mcpServerDao()
}
