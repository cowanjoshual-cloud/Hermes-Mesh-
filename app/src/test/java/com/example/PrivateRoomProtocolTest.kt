package com.example

import com.example.network.PrivateRoomPacket
import com.example.network.PrivateRoomTransport
import com.example.ui.PrivateRoomState
import com.example.ui.withPacket
import com.squareup.moshi.Moshi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateRoomProtocolTest {
    private val adapter = Moshi.Builder().build().adapter(PrivateRoomPacket::class.java)

    private fun frame(json: String) = requireNotNull(adapter.fromJson(json))

    @Test
    fun joinsNativeSocketWithoutChangingSchemeOrPort() {
        assertEquals(
            "https://hub.example.ts.net:8123/ws/android",
            PrivateRoomTransport.endpoint("https://hub.example.ts.net:8123")?.toString()
        )
        assertNull(PrivateRoomTransport.endpoint("https://hub.example.ts.net/another-service"))
        assertNull(PrivateRoomTransport.endpoint("https://name:password@hub.example.ts.net/"))
    }

    @Test
    fun restoresHistoryAndCorrelatesRepliesAndDelivery() {
        val initial = PrivateRoomState(address = "http://hub.example.ts.net:8123", operator = "Josh")
        val snapshot = frame("""{
          "type": "room_snapshot",
          "participants": [{"name":"GreenHouse","online":true}],
          "messages": [{"id":"one","sender":"Josh","target":"GreenHouse","body":"Hello",
                        "delivery":{"GreenHouse":"waiting"}}]
        }""")
        val reply = frame("""{"type":"reply","id":"two","reply_to":"one","sender":"GreenHouse",
                             "target":"@all","body":"Hello from GreenHouse"}""")
        val delivery = frame("""{"type":"room_delivery","id":"one","agent":"GreenHouse","status":"replied"}""")
        val offline = frame("""{"type":"room_roster","participants":[{"name":"GreenHouse","online":false}]}""")
        val connected = initial.withPacket(snapshot)
        assertTrue(connected.connected)
        assertTrue(connected.agents.single().online)

        val finished = connected.withPacket(reply).withPacket(reply).withPacket(delivery).withPacket(offline)
        assertEquals(listOf("one", "two"), finished.messages.map { it.id })
        assertEquals("one", finished.messages.last().replyTo)
        assertEquals("Hello from GreenHouse", finished.messages.last().body)
        assertEquals("replied", finished.messages.first().delivery["GreenHouse"])
        assertFalse(finished.agents.single().online)
    }
}
