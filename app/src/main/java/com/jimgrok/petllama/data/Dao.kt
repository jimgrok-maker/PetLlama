package com.jimgrok.petllama.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface ServerDao {
    @Query("SELECT * FROM servers ORDER BY id DESC")
    fun observeAll(): Flow<List<ServerEntity>>

    @Query("SELECT * FROM servers WHERE id = :id")
    suspend fun getById(id: Long): ServerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(server: ServerEntity): Long

    @Delete
    suspend fun delete(server: ServerEntity)
}

@Dao
interface McpServerDao {
    @Query("SELECT * FROM mcp_servers ORDER BY id DESC")
    fun observeAll(): Flow<List<McpServerEntity>>

    @Query("SELECT * FROM mcp_servers WHERE enabled = 1 ORDER BY id ASC")
    suspend fun listEnabled(): List<McpServerEntity>

    @Query("SELECT COUNT(*) FROM mcp_servers")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(server: McpServerEntity): Long

    @Update
    suspend fun update(server: McpServerEntity)

    @Delete
    suspend fun delete(server: McpServerEntity)
}

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversations WHERE serverId = :serverId ORDER BY updatedAt DESC")
    fun observeAll(serverId: Long): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun getById(id: Long): ConversationEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(conversation: ConversationEntity): Long

    @Update
    suspend fun update(conversation: ConversationEntity)

    @Delete
    suspend fun delete(conversation: ConversationEntity)

    @Query("DELETE FROM conversations WHERE serverId = :serverId")
    suspend fun deleteConversationsForServer(serverId: Long)

    @Query("DELETE FROM messages WHERE conversationId IN (SELECT id FROM conversations WHERE serverId = :serverId)")
    suspend fun deleteMessagesForServer(serverId: Long)

    @Query("DELETE FROM servers WHERE id = :serverId")
    suspend fun deleteServerRow(serverId: Long)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    suspend fun deleteMessagesFor(conversationId: Long)

    @Query("DELETE FROM messages WHERE id IN (:ids)")
    suspend fun deleteMessagesByIds(ids: List<Long>)

    @Query("UPDATE messages SET omittedFromModel = 1 WHERE id IN (:ids)")
    suspend fun markOmitted(ids: List<Long>)

    @Query("UPDATE messages SET omittedFromModel = 0 WHERE conversationId = :conversationId AND omittedFromModel = 1")
    suspend fun clearOmitted(conversationId: Long)

    /** Marks the compacted rows and stores the summary as one step. */
    @Transaction
    suspend fun compactMessages(omit: List<Long>, summary: MessageEntity): Long {
        if (omit.isNotEmpty()) markOmitted(omit)
        return insertMessage(summary)
    }

    /** Removes the conversation and the messages that belong to it. */
    @Transaction
    suspend fun deleteConversation(conversation: ConversationEntity) {
        deleteMessagesFor(conversation.id)
        delete(conversation)
    }

    /** Removes a server along with its conversations and messages. */
    @Transaction
    suspend fun deleteServerCascade(serverId: Long) {
        deleteMessagesForServer(serverId)
        deleteConversationsForServer(serverId)
        deleteServerRow(serverId)
    }

    @Query("SELECT * FROM messages WHERE conversationId = :cid ORDER BY createdAt ASC, id ASC")
    suspend fun messagesFor(cid: Long): List<MessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(m: MessageEntity): Long
}
