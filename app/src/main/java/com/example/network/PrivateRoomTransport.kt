package com.example.network

import android.util.Log
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

@JsonClass(generateAdapter = true)
data class PrivateRoomAgent(val name: String, val online: Boolean)

@JsonClass(generateAdapter = true)
data class PrivateRoomPacket(
    val type: String? = null,
    val id: String? = null,
    val sender: String? = null,
    val target: String? = null,
    val body: String? = null,
    val ts: Long? = null,
    @Json(name = "reply_to") val replyTo: String? = null,
    val failed: Boolean = false,
    val delivery: Map<String, String> = emptyMap(),
    val messages: List<PrivateRoomPacket> = emptyList(),
    val participants: List<PrivateRoomAgent> = emptyList(),
    val agent: String? = null,
    val status: String? = null
)

@JsonClass(generateAdapter = true)
internal data class PrivateRoomPost(val sender: String, val target: String, val body: String)

sealed interface PrivateRoomEvent {
    data class Open(val socket: WebSocket) : PrivateRoomEvent
    data class Packet(val packet: PrivateRoomPacket) : PrivateRoomEvent
    data class End(val status: Int?) : PrivateRoomEvent
}

class PrivateRoomTransport(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()
) {
    private val moshi = Moshi.Builder().build()
    private val incoming = moshi.adapter(PrivateRoomPacket::class.java)
    private val outgoing = moshi.adapter(PrivateRoomPost::class.java)

    fun events(endpoint: HttpUrl): Flow<PrivateRoomEvent> = callbackFlow {
        val request = Request.Builder().url(endpoint).build()
        val socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                trySend(PrivateRoomEvent.Open(webSocket))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val packet = runCatching { incoming.fromJson(text) }.getOrElse { error ->
                    Log.w("PrivateRoom", "Ignoring an invalid room frame: " + error.javaClass.simpleName)
                    return
                } ?: return
                if (trySend(PrivateRoomEvent.Packet(packet)).isFailure) webSocket.cancel()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                channel.close()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                channel.close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                trySend(PrivateRoomEvent.End(response?.code))
                channel.close()
            }
        })
        awaitClose { socket.cancel() }
    }

    fun send(socket: WebSocket, sender: String, target: String, body: String): Boolean =
        socket.send(outgoing.toJson(PrivateRoomPost(sender, target, body)))

    companion object {
        fun endpoint(address: String): HttpUrl? {
            val base = address.trim().toHttpUrlOrNull() ?: return null
            if (base.username.isNotEmpty() || base.password.isNotEmpty() ||
                base.query != null || base.fragment != null || base.encodedPath != "/"
            ) return null
            return base.newBuilder().addPathSegments("ws/android").build()
        }
    }
}
