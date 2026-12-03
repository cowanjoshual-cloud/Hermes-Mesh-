package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.HermesDatabase
import com.example.data.local.ProcessedPacketEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProcessedPacketDaoTest {
    companion object {
        private const val TEST_DB_NAME = "processed_packet_test.db"
    }

    private lateinit var context: Context
    private lateinit var database: HermesDatabase

    @Before
    fun createDatabase() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(TEST_DB_NAME)
        database = buildDatabase()
    }

    @After
    fun closeDatabase() {
        database.close()
        context.deleteDatabase(TEST_DB_NAME)
    }

    private fun buildDatabase(): HermesDatabase =
        Room.databaseBuilder(context, HermesDatabase::class.java, TEST_DB_NAME).build()

    @Test
    fun duplicateEventIdsAreRejected() = runBlocking {
        val dao = database.processedPacketDao()

        val firstInsert = dao.insertIfAbsent(
            ProcessedPacketEntity(eventId = "event-123", processedAtMs = 1_000L)
        )
        assertTrue(firstInsert > 0L)

        // Closing and reopening the database simulates an app process restart.
        database.close()
        database = buildDatabase()
        val duplicateInsert = database.processedPacketDao().insertIfAbsent(
            ProcessedPacketEntity(eventId = "event-123", processedAtMs = 2_000L)
        )

        assertEquals(-1L, duplicateInsert)
    }

    @Test
    fun expiredEventIdsCanBePrunedAndClaimedAgain() = runBlocking {
        val dao = database.processedPacketDao()
        dao.insertIfAbsent(ProcessedPacketEntity(eventId = "event-expired", processedAtMs = 1_000L))

        dao.pruneBefore(cutoffMs = 2_000L)

        val reinserted = dao.insertIfAbsent(
            ProcessedPacketEntity(eventId = "event-expired", processedAtMs = 3_000L)
        )
        assertTrue(reinserted > 0L)
    }
}
