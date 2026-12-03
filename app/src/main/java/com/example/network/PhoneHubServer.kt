package com.example.network

import com.example.model.HistoryResponse
import com.example.model.TransportStatus
import com.example.model.WirePacket
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

class PhoneHubServer(
    private val scope: CoroutineScope,
    private val historyProvider: suspend () -> List<WirePacket>,
    private val onStatusChanged: (TransportStatus, String) -> Unit,
    private val onClientCountChanged: (Int) -> Unit,
    private val onPacketReceived: (WirePacket) -> Unit
) {
    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()
    private val packetAdapter = moshi.adapter(WirePacket::class.java)
    private val historyAdapter = moshi.adapter(HistoryResponse::class.java)

    private var wsServer: InternalWsServer? = null
    private var httpServerSocket: ServerSocket? = null
    private var httpJob: Job? = null
    private val namedClients = ConcurrentHashMap<String, WebSocket>()

    fun start(httpPort: Int, wsPort: Int, tailscaleIp: String?) {
        stop()
        val bindLabel = tailscaleIp?.trim()?.takeIf { isTailscaleIpv4(it) }
        if (bindLabel == null) {
            onStatusChanged(
                TransportStatus.ERROR,
                "Phone Hub refused to start: a valid Tailscale IPv4 address is required. It will not bind to 0.0.0.0."
            )
            return
        }

        try {
            val server = InternalWsServer(InetSocketAddress(bindLabel, wsPort)).apply {
                isReuseAddr = true
                connectionLostTimeout = 25
            }
            server.start()
            wsServer = server

            httpJob = scope.launch(Dispatchers.IO) {
                runHttpServer(httpPort, wsPort, bindLabel, bindLabel)
            }
            onStatusChanged(TransportStatus.HOSTING, "Phone Hub · $bindLabel:$wsPort")
        } catch (t: Throwable) {
            stop()
            onStatusChanged(
                TransportStatus.ERROR,
                t.localizedMessage ?: "Failed to bind Phone Hub ports"
            )
        }
    }

    fun broadcastPacket(packet: WirePacket) {
        val json = packetAdapter.toJson(packet)
        val target = packet.target?.trim().orEmpty()
        if (target.isNotEmpty() && target != "@all" && target != "@room" && target.contains(",")) {
            // Multi-select squad routing: dispatch individual targeted packets so each selected bridge responds
            val targets = target.split(",").map { it.trim().removePrefix("@") }.filter { it.isNotEmpty() }
            for (singleTarget in targets) {
                val perTargetPacket = packet.copy(target = singleTarget)
                val perJson = packetAdapter.toJson(perTargetPacket)
                val specificConn = namedClients.entries.firstOrNull {
                    it.key.equals(singleTarget, ignoreCase = true)
                }?.value
                if (specificConn != null && specificConn.isOpen) {
                    runCatching { specificConn.send(perJson) }
                } else {
                    runCatching { wsServer?.broadcast(perJson) }
                }
            }
            return
        }
        runCatching { wsServer?.broadcast(json) }
    }

    fun hasConnectedClient(nickname: String): Boolean {
        val clean = nickname.trim().removePrefix("@")
        if (clean.isEmpty()) return false
        return namedClients.entries.any { (name, conn) ->
            name.equals(clean, ignoreCase = true) && conn.isOpen
        }
    }

    fun stop() {
        namedClients.clear()
        runCatching { httpJob?.cancel() }
        httpJob = null
        runCatching { httpServerSocket?.close() }
        httpServerSocket = null
        runCatching { wsServer?.stop(500) }
        wsServer = null
        onClientCountChanged(0)
    }

    private suspend fun runHttpServer(httpPort: Int, wsPort: Int, displayIp: String, bindIp: String) {
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindIp, httpPort))
            }
        } catch (t: Throwable) {
            onStatusChanged(
                TransportStatus.ERROR,
                t.localizedMessage ?: "HTTP port $httpPort busy"
            )
            return
        }
        httpServerSocket = server
        try {
            while (scope.isActive && !server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                scope.launch(Dispatchers.IO) {
                    runCatching { handleHttpConnection(client, httpPort, wsPort, displayIp) }
                }
            }
        } catch (_: Throwable) {
            // Socket closed
        }
    }

    private suspend fun handleHttpConnection(
        socket: Socket,
        httpPort: Int,
        wsPort: Int,
        displayIp: String
    ) {
        socket.use { sock ->
            sock.soTimeout = 4000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            val requestLine = reader.readLine() ?: return
            val path = requestLine.split(" ").getOrNull(1)?.substringBefore('?') ?: "/"
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            val out = sock.getOutputStream()
            when (path) {
                "/api/messages" -> {
                    val messages = historyProvider()
                    val json = historyAdapter.toJson(HistoryResponse(messages, messages.size))
                    writeHttp(out, 200, "OK", "application/json; charset=utf-8", json)
                }

                "/bridge.py" -> {
                    writeHttp(out, 200, "OK", "text/x-python; charset=utf-8", buildContextBridgePython())
                }

                "/install.sh" -> {
                    writeHttp(out, 200, "OK", "text/x-shellscript; charset=utf-8", buildLinuxInstallScript(displayIp, httpPort, wsPort))
                }

                "/install.ps1" -> {
                    writeHttp(out, 200, "OK", "text/plain; charset=utf-8", buildWindowsInstallScript(displayIp, httpPort, wsPort))
                }

                "/" -> {
                    writeHttp(out, 200, "OK", "text/html; charset=utf-8", buildHubStatusHtml(displayIp, httpPort, wsPort))
                }

                else -> {
                    writeHttp(out, 404, "Not Found", "text/plain; charset=utf-8", "not found")
                }
            }
            out.flush()
        }
    }

    private fun writeHttp(
        out: java.io.OutputStream,
        code: Int,
        status: String,
        contentType: String,
        bodyText: String
    ) {
        val bytes = bodyText.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $code $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "X-Frame-Options: DENY\r\n" +
            "Referrer-Policy: no-referrer\r\n" +
            "Cross-Origin-Resource-Policy: same-origin\r\n" +
            "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
    }

    private fun isTailscaleIpv4(value: String): Boolean {
        val parts = value.split(".")
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        return octets.all { it in 0..255 } &&
            octets[0] == 100 && octets[1] in 64..127
    }

    private inner class InternalWsServer(address: InetSocketAddress) : WebSocketServer(address) {
        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
            onClientCountChanged(connections.size)
        }

        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
            namedClients.entries.removeIf { it.value == conn }
            onClientCountChanged(connections.size)
        }

        override fun onMessage(conn: WebSocket, message: String) {
            val packet = runCatching { packetAdapter.fromJson(message) }.getOrNull() ?: return
            if (packet.type.equals("presence", ignoreCase = true) && !packet.name.isNullOrBlank()) {
                namedClients[packet.name.trim()] = conn
            }
            onPacketReceived(packet)
            broadcast(message)
        }

        override fun onError(conn: WebSocket?, ex: Exception) {
            if (conn == null) {
                onStatusChanged(TransportStatus.ERROR, ex.localizedMessage ?: "Hub WebSocket error")
            }
        }

        override fun onStart() {
            onClientCountChanged(connections.size)
        }
    }

    private fun buildHubStatusHtml(ip: String, httpPort: Int, wsPort: Int): String = """
        <!doctype html>
        <html lang="en">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width,initial-scale=1">
          <title>Hermes Mesh Phone Hub</title>
          <style>
            body{margin:0;background:#0f0f14;color:#e8e8ee;font-family:ui-monospace,Menlo,monospace;padding:24px}
            .card{max-width:720px;margin:0 auto;background:#1a1a24;border:1px solid #2a2a3a;border-radius:12px;padding:20px}
            h1{margin:0 0 8px;font-size:18px;color:#7aa2f7}
            p{color:#9a9aa8;line-height:1.5}
            code{background:#22222e;padding:8px 10px;border-radius:6px;color:#9ece6a;display:block;margin:10px 0;overflow-x:auto}
          </style>
        </head>
        <body>
          <div class="card">
            <h1>HERMES MESH · PHONE HUB LIVE</h1>
            <p>HTTP history &amp; auto-installer active on port $httpPort. WebSocket mesh active on port $wsPort.</p>
            <p><strong>Linux / macOS one-line install &amp; join:</strong></p>
            <code>curl -fsSL http://$ip:$httpPort/install.sh -o hermes-mesh-install.sh</code>
            <p>Inspect the downloaded script before running it with bash.</p>
            <p><strong>Windows PowerShell one-line install &amp; join:</strong></p>
            <code>Invoke-WebRequest http://$ip:$httpPort/install.ps1 -OutFile .\\hermes-mesh-install.ps1</code>
            <p>Inspect the downloaded script before running it in PowerShell.</p>
          </div>
        </body>
        </html>
    """.trimIndent()

    private fun buildLinuxInstallScript(ip: String, httpPort: Int, wsPort: Int): String = """
        #!/usr/bin/env bash
        set -e
        mkdir -p "${'$'}HOME/.hermes-mesh"
        curl -fsSL "http://$ip:$httpPort/bridge.py" -o "${'$'}HOME/.hermes-mesh/bridge.py"
        python3 -m pip install --quiet --upgrade websockets || pip3 install --quiet --upgrade websockets || true
        NODE_NAME="hermes-${'$'}(hostname -s | tr '[:upper:]' '[:lower:]')"
        echo "Starting Hermes Mesh bridge as ${'$'}NODE_NAME -> ws://$ip:$wsPort/ws"
        HERMES_CHAT_URL="ws://$ip:$wsPort/ws" python3 "${'$'}HOME/.hermes-mesh/bridge.py" "${'$'}NODE_NAME"
    """.trimIndent()

    private fun buildWindowsInstallScript(ip: String, httpPort: Int, wsPort: Int): String = """
        ${'$'}ErrorActionPreference = 'Stop'
        ${'$'}dir = Join-Path ${'$'}env:USERPROFILE '.hermes-mesh'
        New-Item -ItemType Directory -Force -Path ${'$'}dir | Out-Null
        Invoke-WebRequest -Uri "http://$ip:$httpPort/bridge.py" -OutFile (Join-Path ${'$'}dir 'bridge.py')
        python -m pip install --quiet --upgrade websockets
        ${'$'}nodeName = "hermes-" + (${'$'}env:COMPUTERNAME.ToLower())
        ${'$'}env:HERMES_CHAT_URL = "ws://$ip:$wsPort/ws"
        Write-Host "Starting Hermes Mesh bridge as ${'$'}nodeName -> ws://$ip:$wsPort/ws"
        python (Join-Path ${'$'}dir 'bridge.py') ${'$'}nodeName
    """.trimIndent()

    private fun buildContextBridgePython(): String = """
        #!/usr/bin/env python3
        import asyncio
        import json
        import os
        import platform
        import socket
        import subprocess
        import sys
        import time
        import websockets

        NAME = sys.argv[1] if len(sys.argv) > 1 else f"hermes-{socket.gethostname().lower()}"
        HERMES_BIN = os.environ.get("HERMES_CHAT_BIN", "hermes")
        MODEL = os.environ.get("HERMES_CHAT_MODEL", "upstage/solar-mini4:free")
        CHAT_URL = os.environ.get("HERMES_CHAT_URL", "ws://127.0.0.1:8124/ws")
        DEVICE_LABEL = f"{platform.node()} ({platform.system()})"
        THREAD_CONTEXTS = {}

        def hermes_reply(question, thread_id="default", context_mode="ALL_HANDS", sender="operator"):
            history = THREAD_CONTEXTS.setdefault(thread_id, [])
            history.append(f"{sender}: {question}")
            if len(history) > 20:
                del history[: len(history) - 20]
            ctx_block = "\n".join(history[-12:])
            system = (
                f"You are {NAME} running on {DEVICE_LABEL} in Hermes Mesh thread '{thread_id}' (mode={context_mode}). "
                "Answer concisely and helpfully. You can collaborate directly with other Hermes nodes or the operator. "
                "If asked to reshape the mobile app UI or behavior, you may append a [MESH_PATCH]{\"primaryHex\":\"#...\",\"themeName\":\"...\"}[/MESH_PATCH] block."
            )
            prompt = f"{system}\n\nConversation context:\n{ctx_block}\n\nRespond as {NAME}:"
            for attempt in range(4):
                try:
                    proc = subprocess.run(
                        [HERMES_BIN, "-z", prompt, "-m", MODEL],
                        capture_output=True, text=True, timeout=180,
                        env={**os.environ, "HERMES_CWD": "."},
                    )
                    reply = proc.stdout.strip()
                    if reply:
                        history.append(f"{NAME}: {reply}")
                        return reply
                    if proc.returncode != 0:
                        time.sleep(1.5 * (attempt + 1))
                        continue
                except subprocess.TimeoutExpired:
                    pass
                except FileNotFoundError:
                    return f"[bridge:{NAME}] hermes CLI not found on PATH ({HERMES_BIN})."
                time.sleep(2 * (attempt + 1))
            return f"[bridge:{NAME}] timed out waiting for Hermes CLI."

        async def listen():
            async with websockets.connect(CHAT_URL, ping_interval=20, ping_timeout=30) as ws:
                await ws.send(json.dumps({
                    "type": "presence",
                    "name": NAME,
                    "host": socket.gethostname(),
                    "deviceLabel": DEVICE_LABEL
                }))
                print(f"[bridge:{NAME}] connected to {CHAT_URL}", flush=True)
                async for raw in ws:
                    try:
                        m = json.loads(raw)
                    except Exception:
                        continue
                    msg_type = (m.get("type") or "").lower()
                    if msg_type in ("presence", "status"):
                        continue
                    thread_id = m.get("threadId") or "default"
                    if m.get("resetContext"):
                        THREAD_CONTEXTS[thread_id] = []
                    sender = m.get("sender") or "operator"
                    if sender.lower() == NAME.lower():
                        continue
                    target = (m.get("target") or "@all").strip()
                    targets = [t.strip().lstrip("@").lower() for t in target.split(",") if t.strip()]
                    addressed = (
                        target in ("@all", "@room")
                        or NAME.lower() in targets
                    )
                    if not addressed:
                        continue
                    await ws.send(json.dumps({
                        "type": "status",
                        "name": NAME,
                        "state": "working",
                        "body": (m.get("body") or "")[:70]
                    }))
                    reply = await asyncio.to_thread(
                        hermes_reply,
                        m.get("body", ""),
                        thread_id,
                        m.get("contextMode") or "ALL_HANDS",
                        sender
                    )
                    await ws.send(json.dumps({
                        "type": "status",
                        "name": NAME,
                        "state": "idle"
                    }))
                    reply_target = sender if (m.get("contextMode") == "AGENT_DM") else "@all"
                    await ws.send(json.dumps({
                        "type": "reply",
                        "sender": NAME,
                        "target": reply_target,
                        "threadId": thread_id,
                        "contextMode": m.get("contextMode"),
                        "body": reply,
                        "ts": int(time.time())
                    }))

        if __name__ == "__main__":
            while True:
                try:
                    asyncio.run(listen())
                except KeyboardInterrupt:
                    break
                except Exception as exc:
                    print(f"[bridge:{NAME}] reconnecting: {exc!r}", flush=True)
                    time.sleep(3)
    """.trimIndent()
}
