package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Database(
    entities = [AgentSlotEntity::class, ChatMessageEntity::class, ProcessedPacketEntity::class],
    version = 2,
    exportSchema = false
)
abstract class HermesDatabase : RoomDatabase() {
    abstract fun agentSlotDao(): AgentSlotDao
    abstract fun chatMessageDao(): ChatMessageDao
    abstract fun processedPacketDao(): ProcessedPacketDao

    companion object {
        const val MAX_AGENT_SLOTS = 7

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `processed_packet_ids` (" +
                        "`eventId` TEXT NOT NULL, " +
                        "`processedAtMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`eventId`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_processed_packet_ids_processedAtMs` " +
                        "ON `processed_packet_ids` (`processedAtMs`)"
                )
            }
        }

        fun build(context: Context): HermesDatabase {
            lateinit var instance: HermesDatabase
            instance = Room.databaseBuilder(
                context.applicationContext,
                HermesDatabase::class.java,
                "hermes_mesh.db"
            )
                .addMigrations(MIGRATION_1_2)
                .addCallback(object : Callback() {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        super.onCreate(db)
                        CoroutineScope(Dispatchers.IO).launch {
                            val defaults = (1..MAX_AGENT_SLOTS).map { slot ->
                                AgentSlotEntity(
                                    slotIndex = slot,
                                    nickname = "",
                                    tailscaleIp = "",
                                    modelName = "upstage/solar-mini4:free",
                                    colorIndex = (slot - 1) % 7
                                )
                            }
                            instance.agentSlotDao().insertInitialSlots(defaults)
                        }
                    }
                })
                .build()
            return instance
        }
    }
}
