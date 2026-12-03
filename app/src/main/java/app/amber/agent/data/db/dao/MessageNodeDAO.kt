package app.amber.agent.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Update
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import app.amber.agent.data.db.entity.MessageNodeEntity

@Dao
interface MessageNodeDAO {
    @Query("SELECT * FROM message_node WHERE conversation_id = :conversationId ORDER BY node_index ASC")
    suspend fun getNodesOfConversation(conversationId: String): List<MessageNodeEntity>

    @Query("SELECT COUNT(*) FROM message_node WHERE conversation_id = :conversationId")
    suspend fun countNodesOfConversation(conversationId: String): Int

    @Query(
        "SELECT * FROM message_node WHERE conversation_id = :conversationId " +
            "ORDER BY node_index ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getNodesOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int
    ): List<MessageNodeEntity>

    @Query(
        "SELECT * FROM message_node WHERE conversation_id = :conversationId " +
            "AND node_index BETWEEN :startIndex AND :endIndex ORDER BY node_index ASC"
    )
    suspend fun getNodesOfConversationRange(
        conversationId: String,
        startIndex: Int,
        endIndex: Int
    ): List<MessageNodeEntity>

    @Query("SELECT * FROM message_node WHERE conversation_id = :conversationId AND instr(messages, :quotedId) > 0")
    suspend fun getNodesMentioningId(conversationId: String, quotedId: String): List<MessageNodeEntity>

    @Query("SELECT node_index FROM message_node WHERE conversation_id = :conversationId AND id = :nodeId LIMIT 1")
    suspend fun getNodeIndex(
        conversationId: String,
        nodeId: String
    ): Int?

    @Query("SELECT conversation_id FROM message_node WHERE id = :nodeId")
    suspend fun getConversationIdOfNode(nodeId: String): String?

    @Query("SELECT node_index FROM message_node WHERE conversation_id = :conversationId ORDER BY node_index ASC LIMIT 1 OFFSET :offset")
    suspend fun getNodeIndexAtOffset(conversationId: String, offset: Int): Int?

    @Query(
        "SELECT id FROM message_node WHERE conversation_id = :conversationId " +
            "AND node_index BETWEEN :startIndex AND :endIndex"
    )
    suspend fun getNodeIdsOfConversationRange(
        conversationId: String,
        startIndex: Int,
        endIndex: Int
    ): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(nodes: List<MessageNodeEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(node: MessageNodeEntity)

    @Update
    suspend fun update(node: MessageNodeEntity)

    @Query("DELETE FROM message_node WHERE conversation_id = :conversationId")
    suspend fun deleteByConversation(conversationId: String)

    @Query(
        "DELETE FROM message_node WHERE conversation_id = :conversationId " +
            "AND node_index BETWEEN :startIndex AND :endIndex"
    )
    suspend fun deleteByConversationRange(
        conversationId: String,
        startIndex: Int,
        endIndex: Int
    )

    @Query("DELETE FROM message_node WHERE id = :nodeId")
    suspend fun deleteById(nodeId: String)

    // 使用 @RawQuery 绕过 Room 编译期校验，以便使用 json_each() 虚拟表
    @RawQuery
    suspend fun getTokenStatsRaw(query: SupportSQLiteQuery): MessageTokenStats

    @RawQuery
    suspend fun getMessageCountPerDayRaw(query: SupportSQLiteQuery): List<MessageDayCount>

    @RawQuery
    suspend fun findNodeIdContainingMessageRaw(query: SupportSQLiteQuery): MessageNodeId?

    @RawQuery
    suspend fun findNodeIdContainingToolCallRaw(query: SupportSQLiteQuery): MessageNodeId?
}

data class MessageTokenStats(
    val totalMessages: Int = 0,
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
)

data class MessageDayCount(val day: String, val count: Int)

data class MessageNodeId(val id: String)

suspend fun MessageNodeDAO.findNodeIdContainingMessage(
    conversationId: String,
    messageId: String,
): String? = findNodeIdContainingMessageRaw(
    SimpleSQLiteQuery(
        "SELECT mn.id AS id " +
            "FROM message_node mn, json_each(mn.messages) j " +
            "WHERE mn.conversation_id = ? " +
            "AND json_extract(j.value, '$.id') = ? " +
            "LIMIT 1",
        arrayOf(conversationId, messageId)
    )
)?.id

suspend fun MessageNodeDAO.findNodeIdContainingToolCall(
    conversationId: String,
    toolCallId: String,
): String? = findNodeIdContainingToolCallRaw(
    SimpleSQLiteQuery(
        "SELECT mn.id AS id " +
            "FROM message_node mn, json_each(mn.messages) message, " +
            "json_each(json_extract(message.value, '$.parts')) part " +
            "WHERE mn.conversation_id = ? " +
            "AND json_extract(part.value, '$.toolCallId') = ? " +
            "LIMIT 1",
        arrayOf(conversationId, toolCallId)
    )
)?.id

// SQLite json_each() 展开 messages JSON 数组，json_extract() 提取 Token 字段并聚合
private val TOKEN_STATS_SQL = SimpleSQLiteQuery(
    "SELECT COUNT(*) AS totalMessages, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.promptTokens') AS INTEGER)), 0) AS promptTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.completionTokens') AS INTEGER)), 0) AS completionTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cachedTokens') AS INTEGER)), 0) AS cachedTokens " +
        "FROM message_node mn, json_each(mn.messages) j"
)

suspend fun MessageNodeDAO.getTokenStats(): MessageTokenStats = getTokenStatsRaw(TOKEN_STATS_SQL)

// 按用户消息的 createdAt 字段（LocalDateTime ISO 字符串前10位即日期）统计每日消息数
suspend fun MessageNodeDAO.getMessageCountPerDay(startDate: String): List<MessageDayCount> =
    getMessageCountPerDayRaw(
        SimpleSQLiteQuery(
            "SELECT substr(json_extract(j.value, '$.createdAt'), 1, 10) AS day, " +
                "COUNT(*) AS count " +
                "FROM message_node mn, json_each(mn.messages) j " +
                "WHERE json_extract(j.value, '$.role') = 'user' " +
                "AND json_extract(j.value, '$.createdAt') >= ? " +
                "GROUP BY day",
            arrayOf(startDate)
        )
    )
