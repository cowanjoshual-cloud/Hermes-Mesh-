package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Durable event-ID tombstone used to suppress duplicate packet delivery across app restarts.
 * This is deduplication, not sender authentication or a complete replay-defense protocol.
 */
@Entity(
    tableName = "processed_packet_ids",
    indices = [Index(value = ["processedAtMs"])]
)
data class ProcessedPacketEntity(
    @PrimaryKey val eventId: String,
    val processedAtMs: Long
)
