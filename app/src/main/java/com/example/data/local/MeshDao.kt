package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface AgentSlotDao {
    @Query("SELECT * FROM agent_slots ORDER BY slotIndex ASC")
    fun observeAllSlots(): Flow<List<AgentSlotEntity>>

    @Query("SELECT * FROM agent_slots ORDER BY slotIndex ASC")
    suspend fun getAllSlotsOnce(): List<AgentSlotEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSlot(slot: AgentSlotEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertInitialSlots(slots: List<AgentSlotEntity>)

    @Query("UPDATE agent_slots SET lastSeenAt = :timestamp WHERE LOWER(nickname) = LOWER(:nickname)")
    suspend fun updateLastSeenByNickname(nickname: String, timestamp: Long)
}

@Dao
interface ChatMessageDao {
    @Query("SELECT * FROM chat_messages ORDER BY timestampMs ASC")
    fun observeMessages(): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages ORDER BY timestampMs DESC LIMIT :limit")
    suspend fun getRecentMessagesDesc(limit: Int = 200): List<ChatMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: ChatMessageEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessages(messages: List<ChatMessageEntity>)

    @Query("DELETE FROM chat_messages")
    suspend fun clearAll()

    @Query(
        "DELETE FROM chat_messages WHERE id NOT IN (" +
            "SELECT id FROM chat_messages ORDER BY timestampMs DESC LIMIT :keepLimit" +
        ")"
    )
    suspend fun pruneOlderThan(keepLimit: Int = 250)
}

@Dao
interface ProcessedPacketDao {
    /** Returns the inserted row ID, or -1 when this event ID was already recorded. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(event: ProcessedPacketEntity): Long

    @Query("DELETE FROM processed_packet_ids WHERE processedAtMs < :cutoffMs")
    suspend fun pruneBefore(cutoffMs: Long)
}
