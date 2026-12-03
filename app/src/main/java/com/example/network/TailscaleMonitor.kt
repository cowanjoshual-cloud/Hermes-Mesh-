package com.example.network

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.example.model.PingSource
import com.example.model.TailscaleLinkState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.math.min

private const val TAG = "TailscaleMonitor"

data class PingResult(
    val isOnline: Boolean,
    val latencyMs: Long?,
    val source: PingSource
)

data class TailnetPeerProbe(
    val host: String,
    val resolvedIp: String,
    val suggestedNickname: String,
    val deviceLabel: String,
    val isReachable: Boolean,
    val hasRoomServer: Boolean,
    val roomHttpPort: Int = 8123,
    val roomWsPort: Int = 8124,
    val hermesApiBaseUrl: String? = null,
    val detectedModelId: String? = null,
    val openPorts: List<Int> = emptyList(),
    val latencyMs: Long?
)

data class TailscaleStatusEntry(
    val ip: String,
    val hostname: String,
    val osHint: String = ""
)

private data class MdnsResolvedCandidate(
    val hostname: String,
    val ip: String?,
    val port: Int?
)

class TailscaleMonitor(private val context: Context) {

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile
    private var activeVpnNetwork: Network? = null

    @Volatile
    private var activeLanNetwork: Network? = null

    @Volatile
    private var cachedPtrDomain: String? = null

    private val defaultHttpClient = OkHttpClient.Builder()
        .connectTimeout(900, TimeUnit.MILLISECONDS)
        .readTimeout(1500, TimeUnit.MILLISECONDS)
        .build()

    private val chatHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private val apiHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val _linkState = MutableStateFlow(readCurrentLinkState())
    val linkState: StateFlow<TailscaleLinkState> = _linkState.asStateFlow()

    private fun createNetworkCallback() = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = refresh()
    }

    private val internetNetworkCallback = createNetworkCallback()
    private val vpnNetworkCallback = createNetworkCallback()

    init {
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivityManager.registerNetworkCallback(request, internetNetworkCallback)
        }
        runCatching {
            val vpnRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            connectivityManager.registerNetworkCallback(vpnRequest, vpnNetworkCallback)
        }
    }

    fun refresh() {
        _linkState.value = readCurrentLinkState()
    }

    fun stop() {
        runCatching { connectivityManager.unregisterNetworkCallback(internetNetworkCallback) }
        runCatching { connectivityManager.unregisterNetworkCallback(vpnNetworkCallback) }
    }

    private fun readCurrentLinkState(): TailscaleLinkState {
        val activeNetworks = connectivityManager.allNetworks
        var foundVpn: Network? = null
        var foundLan: Network? = null

        for (network in activeNetworks) {
            val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                foundVpn = network
            } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) {
                foundLan = network
            }
        }
        activeVpnNetwork = foundVpn
        activeLanNetwork = foundLan
        val vpnDomains = foundVpn?.let { network ->
            runCatching {
                connectivityManager.getLinkProperties(network)
                    ?.domains
                    ?.split(",", " ", ";")
                    ?.map { it.trim().trimStart('.') }
                    .orEmpty()
            }.getOrDefault(emptyList())
        }.orEmpty()
        val hasTailscaleVpnDomain = vpnDomains.any {
            it.contains(".ts.net", ignoreCase = true)
        }
        val linkDomain = vpnDomains.firstOrNull {
            it.contains(".ts.net", ignoreCase = true)
        } ?: cachedPtrDomain

        var ipv4: String? = null
        var ipv6: String? = null
        var ifaceName: String? = null

        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    val hostAddr = addr.hostAddress?.substringBefore('%') ?: continue
                    if (addr is Inet4Address && isTailscaleIpv4(addr.address)) {
                        ipv4 = hostAddr
                        ifaceName = nif.name
                    } else if (addr is Inet6Address && hostAddr.startsWith("fd7a:115c:a1e0:", ignoreCase = true)) {
                        ipv6 = hostAddr
                        if (ifaceName == null) ifaceName = nif.name
                    }
                }
            }
        }

        return TailscaleLinkState(
            // This field represents a usable Tailscale tunnel, not any VPN app.
            // A generic VPN must not be reported as a connected tailnet.
            isVpnActive = ipv4 != null || ipv6 != null || hasTailscaleVpnDomain,
            tailscaleIpv4 = ipv4,
            tailscaleIpv6 = ipv6,
            interfaceName = ifaceName,
            magicDnsDomain = linkDomain,
            isTailscaleInstalled = isTailscaleAppInstalled()
        )
    }

    private fun discoverMagicDnsDomainSync(): String? {
        val existing = _linkState.value.magicDnsDomain?.takeIf { it.isNotBlank() }
        if (existing != null) return existing

        val selfIp = _linkState.value.tailscaleIpv4 ?: return null
        val parts = selfIp.split(".")
        if (parts.size != 4) return null
        val arpaName = "${parts[3]}.${parts[2]}.${parts[1]}.${parts[0]}.in-addr.arpa"

        val ptrResult = queryQuad100Dns(arpaName, qType = 12, vpnNetwork = activeVpnNetwork)
        val extracted = ptrResult?.let { fqdn ->
            val clean = fqdn.trimEnd('.')
            val dotIdx = clean.indexOf('.')
            if (dotIdx > 0 && clean.substring(dotIdx + 1).contains(".ts.net", ignoreCase = true)) {
                clean.substring(dotIdx + 1)
            } else if (clean.endsWith(".ts.net", ignoreCase = true)) {
                clean
            } else {
                null
            }
        }

        if (!extracted.isNullOrBlank()) {
            cachedPtrDomain = extracted
            _linkState.value = _linkState.value.copy(magicDnsDomain = extracted)
        }
        return extracted
    }

    private fun isTailscaleIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val first = bytes[0].toInt() and 0xFF
        val second = bytes[1].toInt() and 0xFF
        return first == 100 && second in 64..127
    }

    private fun isTailscaleIpString(host: String): Boolean {
        val m = Regex("""^100\.(\d{1,3})\.\d{1,3}\.\d{1,3}$""").matchEntire(host.trim()) ?: return false
        val second = m.groupValues[1].toIntOrNull() ?: return false
        return second in 64..127
    }

    private fun isLanIpString(host: String): Boolean {
        val m = Regex("""^(\d{1,3})\.(\d{1,3})\.\d{1,3}\.\d{1,3}$""").matchEntire(host.trim()) ?: return false
        val a = m.groupValues[1].toIntOrNull() ?: return false
        val b = m.groupValues[2].toIntOrNull() ?: return false
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
    }

    private fun isTailscaleAppInstalled(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    TAILSCALE_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(TAILSCALE_PACKAGE, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openTailscaleOrVpnSettings() {
        runCatching {
            context.sendBroadcast(
                Intent("com.tailscale.ipn.CONNECT_VPN").setPackage(TAILSCALE_PACKAGE)
            )
        }
        val launchIntent = context.packageManager.getLaunchIntentForPackage(TAILSCALE_PACKAGE)
        val intent = (launchIntent ?: Intent(Settings.ACTION_VPN_SETTINGS)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    private fun httpClientForHost(host: String, longTimeout: Boolean = false): OkHttpClient {
        val base = if (longTimeout) chatHttpClient else defaultHttpClient
        val vpn = activeVpnNetwork
        val lan = activeLanNetwork
        val targetNetwork = when {
            isTailscaleIpString(host) || host.contains(".ts.net", true) -> vpn
            isLanIpString(host) -> lan
            !host.contains(".") -> vpn ?: lan
            else -> null
        }
        return if (targetNetwork != null) {
            base.newBuilder()
                .socketFactory(targetNetwork.socketFactory)
                .build()
        } else {
            base
        }
    }

    private fun createSocketForHost(host: String): Socket {
        val vpn = activeVpnNetwork
        val lan = activeLanNetwork
        val factory = when {
            isTailscaleIpString(host) || host.contains(".ts.net", true) -> vpn?.socketFactory
            isLanIpString(host) -> lan?.socketFactory
            else -> null
        }
        return if (factory != null) {
            runCatching { factory.createSocket() }.getOrElse { Socket() }
        } else {
            Socket()
        }
    }

    /**
     * Resolves a hostname across VPN Network DNS, direct UDP Quad100 MagicDNS (100.100.100.100:53), and LAN/system DNS.
     */
    private fun resolveIpForHost(host: String): String? {
        val clean = host.trim()
        if (clean.isEmpty()) return null
        if (Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(clean)) return clean

        val vpn = activeVpnNetwork
        if (vpn != null) {
            // Direct Quad100 MagicDNS UDP A-record query first for .ts.net or bare Tailscale names
            queryQuad100Dns(clean, qType = 1, vpnNetwork = vpn)?.let { return it }
            runCatching {
                val addrs = vpn.getAllByName(clean)
                val v4 = addrs.firstOrNull { it is Inet4Address } ?: addrs.firstOrNull()
                v4?.hostAddress?.let { return it }
            }
        }

        val lan = activeLanNetwork
        if (lan != null) {
            runCatching {
                val addrs = lan.getAllByName(clean)
                val v4 = addrs.firstOrNull { it is Inet4Address } ?: addrs.firstOrNull()
                v4?.hostAddress?.let { return it }
            }
        }

        runCatching {
            InetAddress.getByName(clean).hostAddress?.let { return it }
        }
        return null
    }

    private fun queryQuad100Dns(
        qName: String,
        qType: Int = 1,
        vpnNetwork: Network?,
        timeoutMs: Int = 450
    ): String? {
        return runCatching {
            val baos = ByteArrayOutputStream()
            val dos = DataOutputStream(baos)
            dos.writeShort(0x4D53) // transaction id
            dos.writeShort(0x0100) // standard recursive query
            dos.writeShort(1)      // QDCOUNT
            dos.writeShort(0)      // ANCOUNT
            dos.writeShort(0)      // NSCOUNT
            dos.writeShort(0)      // ARCOUNT
            for (label in qName.trimEnd('.').split('.')) {
                val bytes = label.toByteArray(Charsets.UTF_8)
                if (bytes.isEmpty() || bytes.size > 63) return null
                dos.writeByte(bytes.size)
                dos.write(bytes)
            }
            dos.writeByte(0)
            dos.writeShort(qType) // 1 = A, 12 = PTR
            dos.writeShort(1)     // QCLASS IN
            val query = baos.toByteArray()

            DatagramSocket().use { sock ->
                vpnNetwork?.let { runCatching { it.bindSocket(sock) } }
                sock.soTimeout = timeoutMs
                val dest = InetAddress.getByAddress(byteArrayOf(100, 100, 100, 100))
                sock.send(DatagramPacket(query, query.size, dest, 53))
                val buf = ByteArray(1024)
                val resp = DatagramPacket(buf, buf.size)
                sock.receive(resp)
                parseDnsResponse(buf, resp.length, expectedType = qType)
            }
        }.getOrNull()
    }

    private fun readDnsName(data: ByteArray, length: Int, startIdx: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var idx = startIdx
        var endOffset = -1
        var jumps = 0

        while (idx < length && jumps < 16) {
            val len = data[idx].toInt() and 0xFF
            if (len == 0) {
                if (endOffset == -1) endOffset = idx + 1
                break
            }
            if ((len and 0xC0) == 0xC0) {
                if (idx + 1 >= length) break
                if (endOffset == -1) endOffset = idx + 2
                val ptr = ((len and 0x3F) shl 8) or (data[idx + 1].toInt() and 0xFF)
                idx = ptr
                jumps++
            } else {
                idx++
                if (idx + len > length) break
                if (sb.isNotEmpty()) sb.append('.')
                sb.append(String(data, idx, len, Charsets.UTF_8))
                idx += len
            }
        }
        return sb.toString() to if (endOffset >= 0) endOffset else idx
    }

    private fun parseDnsResponse(data: ByteArray, length: Int, expectedType: Int): String? {
        if (length < 12) return null
        val qdCount = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        val anCount = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)
        if (anCount <= 0) return null

        var idx = 12
        for (q in 0 until qdCount) {
            if (idx >= length) return null
            val (_, nextIdx) = readDnsName(data, length, idx)
            idx = nextIdx + 4 // QTYPE + QCLASS
        }

        for (a in 0 until anCount) {
            if (idx >= length) break
            val (_, afterName) = readDnsName(data, length, idx)
            idx = afterName
            if (idx + 10 > length) break
            val rType = ((data[idx].toInt() and 0xFF) shl 8) or (data[idx + 1].toInt() and 0xFF)
            val rdLen = ((data[idx + 8].toInt() and 0xFF) shl 8) or (data[idx + 9].toInt() and 0xFF)
            idx += 10
            if (idx + rdLen > length) break

            if (expectedType == 1 && rType == 1 && rdLen == 4) {
                return "${data[idx].toInt() and 0xFF}.${data[idx + 1].toInt() and 0xFF}." +
                    "${data[idx + 2].toInt() and 0xFF}.${data[idx + 3].toInt() and 0xFF}"
            } else if (expectedType == 12 && rType == 12) {
                val (ptrName, _) = readDnsName(data, idx + rdLen, idx)
                if (ptrName.isNotBlank()) return ptrName
            }
            idx += rdLen
        }
        return null
    }

    fun resolveHostCandidates(nameOrHost: String): List<String> {
        val cleaned = nameOrHost.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .removePrefix("ws://")
            .removePrefix("wss://")
            .substringBefore("/")
            .substringBefore(":")
            .trim()
        if (cleaned.isEmpty()) return emptyList()

        val domain = linkState.value.magicDnsDomain ?: cachedPtrDomain
        val isNumericIp = Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(cleaned)
        return buildList {
            add(cleaned)
            if (!isNumericIp && !cleaned.contains(".") && !domain.isNullOrBlank()) {
                add("$cleaned.$domain")
            }
        }.distinct()
    }

    suspend fun pingHost(host: String, primaryPort: Int = 8124): PingResult = withContext(Dispatchers.IO) {
        val candidates = resolveHostCandidates(host)
        if (candidates.isEmpty()) {
            return@withContext PingResult(isOnline = false, latencyMs = null, source = PingSource.NONE)
        }

        val candidatePorts = listOf(
            primaryPort, 8123, 8124, 8642, 8000, 8001, 8080, 11434, 1234, 3000, 5000, 7860, 18789, 22, 445, 3389, 80
        ).distinct()

        for (target in candidates) {
            val resolvedIp = resolveIpForHost(target) ?: continue
            for (port in candidatePorts) {
                val start = System.nanoTime()
                try {
                    createSocketForHost(resolvedIp).use { socket ->
                        socket.connect(InetSocketAddress(resolvedIp, port), 450)
                    }
                    val elapsedMs = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
                    return@withContext PingResult(
                        isOnline = true,
                        latencyMs = elapsedMs,
                        source = PingSource.TCP_PROBE
                    )
                } catch (_: ConnectException) {
                    val elapsedMs = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
                    return@withContext PingResult(
                        isOnline = true,
                        latencyMs = elapsedMs,
                        source = PingSource.TCP_PROBE
                    )
                } catch (_: Exception) {
                    // Try next port
                }
            }

            val start = System.nanoTime()
            val reachable = runCatching {
                InetAddress.getByName(resolvedIp).isReachable(600)
            }.getOrDefault(false)
            val elapsedMs = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
            if (reachable) {
                return@withContext PingResult(
                    isOnline = true,
                    latencyMs = elapsedMs,
                    source = PingSource.ICMP_REACHABLE
                )
            }
        }

        PingResult(isOnline = false, latencyMs = null, source = PingSource.NONE)
    }

    /**
     * Zero-configuration multi-channel discovery:
     * 1. Quad100 PTR reverse DNS to recover the exact Tailnet MagicDNS domain (*.ts.net)
     * 2. Tailscale Cloud API v2 (when token configured)
     * 3. Quad100 HTTP + localapi endpoints bound to active VPN network
     * 4. Android NsdManager (with resolveService!) + raw UDP mDNS multicast (224.0.0.251:5353) under MulticastLock
     * 5. Operator & hardware MagicDNS batch resolution directly via 100.100.100.100:53
     * 6. Parallel Wi-Fi/LAN-bound /24 TCP sweep + NetBIOS (UDP 137) + automatic hostname -> MagicDNS promotion
     */
    suspend fun discoverTailnetPeers(
        httpPort: Int = 8123,
        wsPort: Int = 8124,
        tailscaleApiKey: String = "",
        knownHosts: List<String> = emptyList(),
        operatorName: String = ""
    ): List<TailnetPeerProbe> = withContext(Dispatchers.IO) {
        refresh()
        val domain = discoverMagicDnsDomainSync()
        val selfIp = linkState.value.tailscaleIpv4

        val apiEntries = if (tailscaleApiKey.isNotBlank()) {
            fetchTailscaleApiDevices(tailscaleApiKey)
        } else emptyList()

        val quadDeferred = async { fetchQuad100PeerCandidates() }
        val mdnsDeferred = async { discoverMdnsCandidatesWithIps() }
        val procNeighborDeferred = async { readLocalNeighborIps() }

        val quad100Peers = quadDeferred.await()
        val mdnsResults = mdnsDeferred.await()
        val neighborIps = procNeighborDeferred.await()

        val opTokens = operatorName.lowercase()
            .split(" ", "-", "_", ".")
            .map { it.trim() }
            .filter { it.length >= 2 && it.all { ch -> ch.isLetterOrDigit() } }

        val hardwareAliases = buildList {
            addAll(
                listOf(
                    "thinkstation", "p920", "lenovo-p920", "thinkstation-p920", "lenovo-thinkstation",
                    "lenovo-thinkstation-p920", "lenovo", "lenovop920",
                    "laptop", "laptop-1", "laptop-2", "laptop-3", "laptop1", "laptop2", "laptop3",
                    "hermes", "hermes-1", "hermes-2", "hermes-3", "hermes1", "hermes2", "hermes3",
                    "hermes-a", "hermes-b", "hermes-c", "hermes-hub", "hermes-server", "hermes-p920",
                    "workstation", "desktop", "server", "homelab", "main", "pc", "pc1", "pc2", "pc3",
                    "linux", "ubuntu", "debian", "arch", "fedora", "pop-os",
                    "windows", "win11", "win10", "wsl", "mac", "macbook", "thinkpad", "ideapad",
                    "dell", "hp", "asus", "acer", "msi"
                )
            )
            opTokens.forEach { op ->
                add(op)
                add("$op-p920")
                add("$op-thinkstation")
                add("$op-pc")
                add("$op-desktop")
                add("$op-laptop")
                add("$op-laptop-1")
                add("$op-laptop-2")
                add("$op-laptop1")
                add("$op-laptop2")
                add("$op-hermes")
                add("p920-$op")
                add("laptop-$op")
            }
        }

        // Resolve candidate hostnames via fast UDP DNS to 100.100.100.100:53 ONLY when VPN is active
        val rawHostnames = (
            knownHosts +
                apiEntries.map { it.hostname } +
                quad100Peers +
                mdnsResults.map { it.hostname } +
                hardwareAliases
            ).map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        val resolvedTailscaleDnsTargets = mutableListOf<Pair<String, String>>() // host -> resolvedIp
        if (activeVpnNetwork != null) {
            val dnsQueryNames = rawHostnames.flatMap { name ->
                val isIp = Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(name)
                if (isIp) {
                    emptyList()
                } else if (!name.contains(".") && !domain.isNullOrBlank()) {
                    listOf("$name.$domain", name)
                } else {
                    listOf(name)
                }
            }.distinct()

            val dnsSem = Semaphore(24)
            coroutineScope {
                dnsQueryNames.map { fqdn ->
                    async {
                        dnsSem.withPermit {
                            val ip = resolveIpForHost(fqdn)
                            if (ip != null && ip != selfIp) {
                                fqdn to ip
                            } else null
                        }
                    }
                }.awaitAll().filterNotNull().let { resolvedTailscaleDnsTargets.addAll(it) }
            }
        }

        // Combine explicit IP targets from API, Quad100, knownHosts, mDNS IPs, neighbor table, and MagicDNS hits
        val explicitIpTargets = (
            knownHosts.filter { Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(it) } +
                apiEntries.map { it.ip } +
                quad100Peers.filter { isTailscaleIpString(it) } +
                mdnsResults.mapNotNull { it.ip } +
                neighborIps
            ).distinct().filter { it.isNotBlank() && it != selfIp }

        val targetHostToIp = LinkedHashMap<String, String>()
        resolvedTailscaleDnsTargets.forEach { (host, ip) ->
            if (ip != selfIp) targetHostToIp.putIfAbsent(ip, host)
        }
        explicitIpTargets.forEach { ip ->
            val hintHost = apiEntries.firstOrNull { it.ip == ip }?.hostname
                ?: mdnsResults.firstOrNull { it.ip == ip }?.hostname
                ?: ip
            targetHostToIp.putIfAbsent(ip, hintHost)
        }

        val directProbes = coroutineScope {
            targetHostToIp.entries.chunked(16).flatMap { batch ->
                batch.map { (ip, hostLabel) ->
                    val hint = apiEntries.firstOrNull { it.ip == ip || it.hostname.equals(hostLabel, true) }
                    async {
                        probeSinglePeer(
                            host = hostLabel,
                            preResolvedIp = ip,
                            httpPort = httpPort,
                            wsPort = wsPort,
                            explicitNick = hint?.hostname?.substringBefore(".")
                                ?: mdnsResults.firstOrNull { it.ip == ip }?.hostname?.substringBefore(".")
                                ?: hostLabel.takeIf { !Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(it) }?.substringBefore("."),
                            osHint = hint?.osHint.orEmpty()
                        )
                    }
                }.awaitAll()
            }
        }.filterNotNull()

        // Parallel Wi-Fi / LAN sweep bound to activeLanNetwork
        val lanTargets = collectLocalLanSubnetTargets()
        val lanProbes = if (lanTargets.isNotEmpty()) {
            val lanSem = Semaphore(24)
            coroutineScope {
                lanTargets.map { lanIp ->
                    async {
                        lanSem.withPermit {
                            probeLanFastHost(lanIp, httpPort, wsPort)
                        }
                    }
                }.awaitAll()
            }.filterNotNull()
        } else emptyList()

        // Cross-bridge: for any LAN host whose hostname was discovered, check if it ALSO has a Tailscale MagicDNS IP!
        val crossTailscaleProbes = if (activeVpnNetwork != null && !domain.isNullOrBlank()) {
            val existingIps = (directProbes + lanProbes).map { it.resolvedIp }.toSet()
            val hostGuesses = lanProbes
                .map { it.host.substringBefore(".") }
                .filter { it.isNotBlank() && !Regex("""^\d+.*""").matches(it) }
                .distinct()
            coroutineScope {
                hostGuesses.map { shortHost ->
                    async {
                        val fqdn = "$shortHost.$domain"
                        val tsIp = resolveIpForHost(fqdn)
                        if (tsIp != null && tsIp != selfIp && tsIp !in existingIps) {
                            probeSinglePeer(
                                host = fqdn,
                                preResolvedIp = tsIp,
                                httpPort = httpPort,
                                wsPort = wsPort,
                                explicitNick = shortHost
                            )
                        } else null
                    }
                }.awaitAll()
            }.filterNotNull()
        } else emptyList()

        val allProbes = directProbes + crossTailscaleProbes + lanProbes

        // Filter out likely home routers (.1/.254) unless they explicitly run Hermes/AI ports
        val filtered = allProbes.filter { probe ->
            val hasAiService = probe.hasRoomServer ||
                probe.hermesApiBaseUrl != null ||
                probe.openPorts.any { it in AI_SERVICE_PORTS }
            val isLikelyGateway = probe.resolvedIp.endsWith(".1") || probe.resolvedIp.endsWith(".254")
            val isWorkstation = probe.openPorts.any { it in WORKSTATION_PORTS } || isTailscaleIpString(probe.resolvedIp)
            hasAiService || (!isLikelyGateway && isWorkstation)
        }

        // Deduplicate cleanly by resolved IP AND prefer Hermes/AI nodes & Tailscale IPs first
        val deduped = LinkedHashMap<String, TailnetPeerProbe>()
        for (probe in filtered) {
            val key = probe.resolvedIp.ifBlank { probe.host }
            val existing = deduped[key]
            if (existing == null ||
                (!existing.hasRoomServer && probe.hasRoomServer) ||
                (existing.hermesApiBaseUrl == null && probe.hermesApiBaseUrl != null) ||
                probe.openPorts.size > existing.openPorts.size ||
                (existing.host == existing.resolvedIp && probe.host != probe.resolvedIp)
            ) {
                deduped[key] = probe
            }
        }

        deduped.values.sortedWith(
            compareByDescending<TailnetPeerProbe> { it.hasRoomServer }
                .thenByDescending { it.hermesApiBaseUrl != null }
                .thenByDescending { it.openPorts.any { p -> p in AI_SERVICE_PORTS } }
                .thenByDescending { isTailscaleIpString(it.resolvedIp) }
                .thenBy { it.latencyMs ?: Long.MAX_VALUE }
        )
    }

    suspend fun probeExplicitPeers(
        entries: List<TailscaleStatusEntry>,
        httpPort: Int = 8123,
        wsPort: Int = 8124
    ): List<TailnetPeerProbe> = withContext(Dispatchers.IO) {
        coroutineScope {
            entries.map { entry ->
                async {
                    probeSinglePeer(
                        host = entry.ip.ifBlank { entry.hostname },
                        preResolvedIp = entry.ip.takeIf { it.isNotBlank() },
                        httpPort = httpPort,
                        wsPort = wsPort,
                        explicitNick = entry.hostname.substringBefore(".").ifBlank { null },
                        osHint = entry.osHint,
                        allowUnreachable = entry.ip.isNotBlank()
                    )
                }
            }.awaitAll()
        }.filterNotNull()
    }

    fun parseTailscaleStatusOrIps(rawText: String): List<TailscaleStatusEntry> {
        val results = mutableListOf<TailscaleStatusEntry>()
        val seenIps = HashSet<String>()
        val ipRegex = Regex("""\b(100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d{1,3}\.\d{1,3}|\d{1,3}(?:\.\d{1,3}){3})\b""")

        for (rawLine in rawText.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val segments = if (line.contains(",") && !line.contains("\t") && line.split(",").size > 1) {
                line.split(",")
            } else {
                listOf(line)
            }
            for (seg in segments) {
                val cleanSeg = seg.trim()
                val ipMatch = ipRegex.find(cleanSeg)
                if (ipMatch != null) {
                    val ip = ipMatch.groupValues[1]
                    if (!seenIps.add(ip)) continue
                    val tokens = cleanSeg.split(Regex("\\s+")).filter { it.isNotBlank() }
                    val hostToken = tokens.firstOrNull { t ->
                        t != ip && !t.contains("@") && !t.equals("-", true)
                    }.orEmpty()
                    val osToken = tokens.firstOrNull { t ->
                        t.lowercase() in setOf("linux", "windows", "macos", "android", "freebsd")
                    }.orEmpty()
                    results.add(TailscaleStatusEntry(ip = ip, hostname = hostToken, osHint = osToken))
                } else if (cleanSeg.contains(".ts.net", ignoreCase = true) || cleanSeg.matches(Regex("""^[a-zA-Z0-9-]+$"""))) {
                    results.add(TailscaleStatusEntry(ip = "", hostname = cleanSeg))
                }
            }
        }
        return results
    }

    private fun fetchTailscaleApiDevices(apiKey: String): List<TailscaleStatusEntry> {
        return runCatching {
            val req = Request.Builder()
                .url("https://api.tailscale.com/api/v2/tailnet/-/devices")
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .get()
                .build()
            apiHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Tailscale API devices returned ${resp.code}")
                    return emptyList()
                }
                val json = JSONObject(resp.body?.string().orEmpty())
                val arr = json.optJSONArray("devices") ?: JSONArray()
                val out = mutableListOf<TailscaleStatusEntry>()
                for (i in 0 until arr.length()) {
                    val dev = arr.optJSONObject(i) ?: continue
                    val addrs = dev.optJSONArray("addresses") ?: JSONArray()
                    val ipv4 = (0 until addrs.length())
                        .map { addrs.optString(it) }
                        .firstOrNull { isTailscaleIpString(it) }
                        ?: continue
                    val name = dev.optString("hostname").ifBlank { dev.optString("name") }
                    val os = dev.optString("os")
                    out.add(TailscaleStatusEntry(ip = ipv4, hostname = name, osHint = os))
                }
                out
            }
        }.onFailure { e ->
            Log.w(TAG, "Tailscale API lookup failed", e)
        }.getOrDefault(emptyList())
    }

    private suspend fun discoverMdnsCandidatesWithIps(): List<MdnsResolvedCandidate> {
        val found = Collections.synchronizedList(mutableListOf<MdnsResolvedCandidate>())
        val wifiMgr = runCatching {
            context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        }.getOrNull()
        val multicastLock = runCatching {
            wifiMgr?.createMulticastLock("hermes_mesh_mdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        try {
            coroutineScope {
                val nsdJob = async { discoverViaNsdManager() }
                val rawMdnsJob = async { discoverViaRawMdnsUdp() }
                found.addAll(nsdJob.await())
                found.addAll(rawMdnsJob.await())
            }
        } finally {
            runCatching { multicastLock?.release() }
        }
        return found.distinctBy { "${it.hostname.lowercase()}:${it.ip.orEmpty()}" }
    }

    private suspend fun discoverViaNsdManager(): List<MdnsResolvedCandidate> {
        val nsd = runCatching {
            context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        }.getOrNull() ?: return emptyList()

        val found = Collections.synchronizedList(mutableListOf<MdnsResolvedCandidate>())
        val types = listOf(
            "_workstation._tcp.",
            "_ssh._tcp.",
            "_sftp-ssh._tcp.",
            "_smb._tcp.",
            "_http._tcp.",
            "_rfb._tcp.",
            "_rdp._tcp.",
            "_hermes._tcp.",
            "_ollama._tcp."
        )
        val listeners = mutableListOf<NsdManager.DiscoveryListener>()
        val seenServices = Collections.synchronizedSet(HashSet<String>())

        withTimeoutOrNull(2000L) {
            for (svcType in types) {
                val listener = object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(regType: String?) {}
                    override fun onServiceFound(service: NsdServiceInfo) {
                        val rawName = service.serviceName.orEmpty().trim()
                        val clean = rawName.substringBefore(" [").substringBefore(".").trim()
                        val key = "${service.serviceType}:$rawName"
                        if (clean.isNotEmpty()) {
                            found.add(MdnsResolvedCandidate(clean, ip = null, port = null))
                        }
                        if (seenServices.add(key)) {
                            @Suppress("DEPRECATION")
                            runCatching {
                                nsd.resolveService(service, object : NsdManager.ResolveListener {
                                    override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
                                    override fun onServiceResolved(resolved: NsdServiceInfo?) {
                                        val hostAddr = resolved?.host?.hostAddress?.takeIf {
                                            it.count { ch -> ch == '.' } == 3
                                        }
                                        val hostName = resolved?.host?.hostName
                                            ?.removeSuffix(".local")
                                            ?.substringBefore(".")
                                            ?.trim()
                                            ?.takeIf { it.isNotEmpty() && !it.matches(Regex("""^\d+.*""")) }
                                            ?: clean
                                        if (hostName.isNotEmpty() || hostAddr != null) {
                                            found.add(
                                                MdnsResolvedCandidate(
                                                    hostname = hostName.ifBlank { hostAddr.orEmpty() },
                                                    ip = hostAddr,
                                                    port = resolved?.port?.takeIf { it > 0 }
                                                )
                                            )
                                        }
                                    }
                                })
                            }
                        }
                    }

                    override fun onServiceLost(service: NsdServiceInfo) {}
                    override fun onDiscoveryStopped(serviceType: String?) {}
                    override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {}
                    override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
                }
                listeners.add(listener)
                runCatching { nsd.discoverServices(svcType, NsdManager.PROTOCOL_DNS_SD, listener) }
            }
            delay(1700L)
        }
        listeners.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
        return found.toList()
    }

    private fun discoverViaRawMdnsUdp(): List<MdnsResolvedCandidate> {
        val out = mutableListOf<MdnsResolvedCandidate>()
        runCatching {
            val mdnsGroup = InetAddress.getByName("224.0.0.251")
            MulticastSocket(null).use { sock ->
                sock.reuseAddress = true
                sock.bind(InetSocketAddress(0))
                activeLanNetwork?.let { runCatching { it.bindSocket(sock) } }
                sock.soTimeout = 900

                val queries = listOf(
                    "_services._dns-sd._udp.local",
                    "_workstation._tcp.local",
                    "_ssh._tcp.local",
                    "_http._tcp.local"
                )
                for (q in queries) {
                    val pkt = buildMdnsPtrQuery(q)
                    sock.send(DatagramPacket(pkt, pkt.size, mdnsGroup, 5353))
                }

                val deadline = System.currentTimeMillis() + 1100L
                val buf = ByteArray(2048)
                while (System.currentTimeMillis() < deadline) {
                    val dp = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(dp)
                        val senderIp = dp.address?.hostAddress?.takeIf {
                            it.count { ch -> ch == '.' } == 3
                        }
                        val names = extractLocalHostnamesFromMdnsPacket(buf, dp.length)
                        if (names.isNotEmpty()) {
                            names.forEach { h ->
                                out.add(MdnsResolvedCandidate(hostname = h, ip = senderIp, port = null))
                            }
                        } else if (senderIp != null) {
                            out.add(MdnsResolvedCandidate(hostname = senderIp, ip = senderIp, port = null))
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        }
        return out
    }

    private fun buildMdnsPtrQuery(serviceDomain: String): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        dos.writeShort(0) // mDNS transaction id = 0
        dos.writeShort(0) // standard query
        dos.writeShort(1) // QDCOUNT = 1
        dos.writeShort(0)
        dos.writeShort(0)
        dos.writeShort(0)
        for (label in serviceDomain.split('.')) {
            val b = label.toByteArray(Charsets.UTF_8)
            dos.writeByte(b.size)
            dos.write(b)
        }
        dos.writeByte(0)
        dos.writeShort(12) // PTR
        dos.writeShort(1)  // IN
        return baos.toByteArray()
    }

    private fun extractLocalHostnamesFromMdnsPacket(data: ByteArray, length: Int): List<String> {
        val text = String(data, 0, min(length, data.size), Charsets.ISO_8859_1)
        return Regex("""([a-zA-Z0-9][a-zA-Z0-9\-]{1,30})(?=\x05local|\.local)""")
            .findAll(text)
            .map { it.groupValues[1] }
            .filter { !it.startsWith("_") }
            .distinct()
            .toList()
    }

    private fun queryNetbiosName(ip: String): String? {
        return runCatching {
            val query = byteArrayOf(
                0x13, 0x37, // Transaction ID
                0x00, 0x00, // Flags
                0x00, 0x01, // Questions = 1
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x20, // Name length 32
                0x43, 0x4B, // "*" encoded
                0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                0x00, // Terminator
                0x00, 0x21, // NBSTAT
                0x00, 0x01  // IN
            )
            DatagramSocket().use { sock ->
                activeLanNetwork?.let { runCatching { it.bindSocket(sock) } }
                sock.soTimeout = 300
                val dest = InetAddress.getByName(ip)
                sock.send(DatagramPacket(query, query.size, dest, 137))
                val buf = ByteArray(512)
                val resp = DatagramPacket(buf, buf.size)
                sock.receive(resp)
                if (resp.length > 57) {
                    val count = buf[56].toInt() and 0xFF
                    if (count > 0 && resp.length >= 57 + 18) {
                        val rawName = String(buf, 57, 15, Charsets.US_ASCII).trim()
                        rawName.takeIf { it.isNotBlank() && !it.startsWith("__") }
                    } else null
                } else null
            }
        }.getOrNull()
    }

    private fun readLocalNeighborIps(): List<String> {
        val out = linkedSetOf<String>()
        runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("ip", "-4", "neigh", "show"))
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            Regex("""\b(\d{1,3}(?:\.\d{1,3}){3})\b""").findAll(text).forEach { m ->
                val ip = m.groupValues[1]
                if (!ip.startsWith("127.") && ip != "100.100.100.100") {
                    out.add(ip)
                }
            }
        }
        return out.toList()
    }

    private suspend fun probeSinglePeer(
        host: String,
        preResolvedIp: String? = null,
        httpPort: Int,
        wsPort: Int,
        explicitNick: String? = null,
        osHint: String = "",
        allowUnreachable: Boolean = false
    ): TailnetPeerProbe? = withContext(Dispatchers.IO) {
        val resolvedIp = preResolvedIp ?: resolveIpForHost(host) ?: if (allowUnreachable) host else return@withContext null
        if (resolvedIp == linkState.value.tailscaleIpv4) return@withContext null

        val candidateProbePorts = listOf(
            httpPort, wsPort, 8123, 8124, 8642, 8000, 8001, 8080, 8081,
            11434, 1234, 3000, 5000, 7860, 18789, 22, 445, 3389
        ).distinct()

        val openPorts = Collections.synchronizedList(mutableListOf<Int>())
        var minLatency: Long? = null
        var gotRefused = false

        coroutineScope {
            candidateProbePorts.map { p ->
                async {
                    val start = System.nanoTime()
                    try {
                        createSocketForHost(resolvedIp).use { socket ->
                            socket.connect(InetSocketAddress(resolvedIp, p), 520)
                        }
                        val ms = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
                        synchronized(openPorts) {
                            if (minLatency == null || ms < minLatency!!) minLatency = ms
                            openPorts.add(p)
                        }
                    } catch (_: ConnectException) {
                        val ms = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
                        synchronized(openPorts) {
                            if (minLatency == null || ms < minLatency!!) minLatency = ms
                            gotRefused = true
                        }
                    } catch (_: Exception) {
                        // Timeout
                    }
                }
            }.awaitAll()
        }

        val sortedPorts = openPorts.sorted()
        val reachable = sortedPorts.isNotEmpty() || gotRefused
        if (!reachable && !allowUnreachable) return@withContext null

        val roomPort = sortedPorts.firstOrNull { port ->
            port in setOf(httpPort, 8123, 8000, 8080, 5000, 3000) &&
                isHermesServerEndpoint(resolvedIp, port)
        }
        val apiInfo = discoverHttpHermesApi(resolvedIp, sortedPorts)

        val resolvedHostFallback = if (explicitNick.isNullOrBlank() && Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(host)) {
            queryNetbiosName(resolvedIp) ?: runCatching {
                InetAddress.getByName(resolvedIp).canonicalHostName.substringBefore(".")
            }.getOrNull()?.takeIf { it.isNotBlank() && !it.matches(Regex("""^\d+.*""")) }
        } else null

        val shortName = explicitNick
            ?.takeIf { it.isNotBlank() }
            ?: resolvedHostFallback
            ?: host.substringBefore(".")
        val deviceLabel = buildString {
            append(inferHardwareLabel(shortName))
            if (osHint.isNotBlank() && !inferHardwareLabel(shortName).contains(osHint, true)) {
                append(" · $osHint")
            }
        }
        val suggestedNick = when {
            shortName.startsWith("hermes", ignoreCase = true) -> shortName.lowercase()
            Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(shortName) -> "hermes-${shortName.substringAfterLast(".")}"
            else -> "hermes-${shortName.lowercase().take(20)}"
        }

        TailnetPeerProbe(
            host = if (Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(host) && !resolvedHostFallback.isNullOrBlank()) resolvedHostFallback else host,
            resolvedIp = resolvedIp,
            suggestedNickname = suggestedNick,
            deviceLabel = deviceLabel,
            isReachable = reachable,
            hasRoomServer = roomPort != null,
            roomHttpPort = roomPort ?: httpPort,
            roomWsPort = if (roomPort != null) roomPort + 1 else wsPort,
            hermesApiBaseUrl = apiInfo?.first,
            detectedModelId = apiInfo?.second,
            openPorts = sortedPorts,
            latencyMs = minLatency
        )
    }

    private suspend fun probeLanFastHost(
        lanIp: String,
        httpPort: Int,
        wsPort: Int
    ): TailnetPeerProbe? = withContext(Dispatchers.IO) {
        val fastPorts = listOf(
            httpPort, wsPort, 8123, 8124, 8642, 8000, 8001, 8080,
            11434, 1234, 3000, 5000, 7860, 18789, 22, 445, 3389
        ).distinct()
        val openPorts = Collections.synchronizedList(mutableListOf<Int>())
        var minMs: Long? = null
        var gotRefused = false

        coroutineScope {
            fastPorts.map { p ->
                async {
                    val start = System.nanoTime()
                    try {
                        val sock = activeLanNetwork?.let { runCatching { it.socketFactory.createSocket() }.getOrNull() } ?: Socket()
                        sock.use { s -> s.connect(InetSocketAddress(lanIp, p), 280) }
                        val ms = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
                        synchronized(openPorts) {
                            if (minMs == null || ms < minMs!!) minMs = ms
                            openPorts.add(p)
                        }
                    } catch (_: ConnectException) {
                        val ms = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
                        synchronized(openPorts) {
                            if (minMs == null || ms < minMs!!) minMs = ms
                            gotRefused = true
                        }
                    } catch (_: Exception) {
                        // Timed out
                    }
                }
            }.awaitAll()
        }

        val sortedPorts = openPorts.sorted()
        if (sortedPorts.isEmpty() && !gotRefused) return@withContext null

        val hostName = queryNetbiosName(lanIp) ?: runCatching {
            val dnsName = activeLanNetwork?.getByName(lanIp)?.canonicalHostName
                ?: InetAddress.getByName(lanIp).canonicalHostName
            dnsName.substringBefore(".")
        }.getOrDefault("").takeIf { it.isNotBlank() && !it.matches(Regex("""^\d+.*""")) }

        // Only keep LAN hosts that either have open AI/Hermes/workstation ports OR resolved a non-router computer name
        val hasSignificantPort = sortedPorts.any { it in AI_SERVICE_PORTS || it in WORKSTATION_PORTS }
        if (!hasSignificantPort && hostName == null) return@withContext null

        val roomPort = sortedPorts.firstOrNull { isHermesServerEndpoint(lanIp, it) }
        val apiInfo = discoverHttpHermesApi(lanIp, sortedPorts)
        val shortName = hostName ?: "lan-${lanIp.substringAfterLast(".")}"

        TailnetPeerProbe(
            host = hostName ?: lanIp,
            resolvedIp = lanIp,
            suggestedNickname = if (shortName.startsWith("hermes", true)) shortName.lowercase() else "hermes-${shortName.lowercase().take(20)}",
            deviceLabel = inferHardwareLabel(hostName ?: lanIp),
            isReachable = true,
            hasRoomServer = roomPort != null,
            roomHttpPort = roomPort ?: httpPort,
            roomWsPort = if (roomPort != null) roomPort + 1 else wsPort,
            hermesApiBaseUrl = apiInfo?.first,
            detectedModelId = apiInfo?.second,
            openPorts = sortedPorts,
            latencyMs = minMs
        )
    }

    /**
     * Checks open HTTP ports on a host for Hermes / OpenAI-compatible (`/v1/models`, `/api/tags`, `/health`, `/`).
     */
    private fun discoverHttpHermesApi(host: String, openPorts: List<Int>): Pair<String, String?>? {
        val candidateHttpPorts = openPorts.filter {
            it in setOf(8642, 8000, 8001, 8080, 8081, 11434, 1234, 3000, 5000, 7860, 18789, 8123, 80)
        }
        val client = httpClientForHost(host)
        for (port in candidateHttpPorts) {
            runCatching {
                val req = Request.Builder().url("http://$host:$port/v1/models").get().build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        val modelId = runCatching {
                            JSONObject(body).optJSONArray("data")?.optJSONObject(0)?.optString("id")
                        }.getOrNull()
                        return "http://$host:$port/v1/chat/completions" to modelId
                    }
                }
            }
            runCatching {
                val req = Request.Builder().url("http://$host:$port/api/tags").get().build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        val modelId = runCatching {
                            JSONObject(body).optJSONArray("models")?.optJSONObject(0)?.optString("name")
                        }.getOrNull()
                        return "http://$host:$port/v1/chat/completions" to modelId
                    }
                }
            }
            // Check generic Hermes/AI web/health root endpoints
            for (path in listOf("/health", "/api/health", "/")) {
                runCatching {
                    val req = Request.Builder().url("http://$host:$port$path").get().build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body?.string().orEmpty().lowercase()
                            if (body.contains("hermes") || body.contains("ollama") || body.contains("open webui") ||
                                body.contains("lm studio") || body.contains("vllm") || body.contains("\"status\":\"ok\"")
                            ) {
                                return "http://$host:$port/v1/chat/completions" to null
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    suspend fun sendOpenAiCompatibleChat(
        endpointUrl: String,
        modelName: String,
        systemPrompt: String,
        userPrompt: String
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val host = endpointUrl.removePrefix("http://").removePrefix("https://").substringBefore(":").substringBefore("/")
            val client = httpClientForHost(host, longTimeout = true)
            val payload = JSONObject().apply {
                put("model", modelName.ifBlank { "default" })
                put("messages", JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", userPrompt)
                    })
                })
                put("stream", false)
            }
            val req = Request.Builder()
                .url(endpointUrl)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("HTTP ${resp.code}: ${raw.take(140)}"))
                }
                val json = JSONObject(raw)
                val reply = json.optJSONArray("choices")
                    ?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content")
                    ?.trim()
                    ?: json.optJSONObject("message")?.optString("content")?.trim()
                    ?: json.optString("response").trim()
                if (reply.isBlank()) {
                    Result.failure(IllegalStateException("Empty reply from HTTP endpoint"))
                } else {
                    Result.success(reply)
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun inferHardwareLabel(hostOrName: String): String {
        val lower = hostOrName.lowercase()
        return when {
            "p920" in lower || "thinkstation" in lower -> "Lenovo ThinkStation P920"
            "laptop-1" in lower || "laptop1" in lower -> "Laptop 1"
            "laptop-2" in lower || "laptop2" in lower -> "Laptop 2"
            "laptop" in lower -> "Laptop Node"
            "mac" in lower -> "Mac Workstation"
            "desktop" in lower || "workstation" in lower -> "Desktop Workstation"
            "ubuntu" in lower || "linux" in lower -> "Linux Computer"
            "windows" in lower || "win" in lower -> "Windows PC"
            else -> "Node ($hostOrName)"
        }
    }

    suspend fun discoverHermesServer(httpPort: Int = 8123): String? = withContext(Dispatchers.IO) {
        val peers = discoverTailnetPeers(httpPort = httpPort, wsPort = httpPort + 1)
        peers.firstOrNull { it.hasRoomServer }?.let { return@withContext it.resolvedIp.ifBlank { it.host } }
        null
    }

    private fun isHermesServerEndpoint(host: String, httpPort: Int): Boolean {
        return runCatching {
            val req = Request.Builder()
                .url("http://$host:$httpPort/api/messages")
                .get()
                .build()
            httpClientForHost(host).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return false
                val body = resp.body?.string().orEmpty()
                body.contains("\"messages\"") && body.contains("\"count\"")
            }
        }.getOrDefault(false)
    }

    private fun fetchQuad100PeerCandidates(): List<String> {
        val client = activeVpnNetwork?.let { vpn ->
            defaultHttpClient.newBuilder()
                .connectTimeout(1600, TimeUnit.MILLISECONDS)
                .readTimeout(2000, TimeUnit.MILLISECONDS)
                .socketFactory(vpn.socketFactory)
                .build()
        } ?: defaultHttpClient

        val endpoints = listOf(
            "http://100.100.100.100/",
            "http://100.100.100.100/localapi/v0/status",
            "http://[fd7a:115c:a1e0::53]/"
        )
        val collected = linkedSetOf<String>()
        for (url in endpoints) {
            runCatching {
                val req = Request.Builder().url(url).get().build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body?.string().orEmpty()
                    Regex("""([a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)*\.ts\.net)""")
                        .findAll(body)
                        .forEach { collected.add(it.groupValues[1]) }
                    Regex("""\b(100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d{1,3}\.\d{1,3})\b""")
                        .findAll(body)
                        .map { it.groupValues[1] }
                        .filter { it != "100.100.100.100" }
                        .forEach { collected.add(it) }
                }
            }
        }
        return collected.take(48)
    }

    private fun collectLocalLanSubnetTargets(): List<String> {
        val prefixes = mutableSetOf<String>()
        val selfIps = mutableSetOf<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !isTailscaleIpv4(addr.address)) {
                        val b = addr.address
                        val first = b[0].toInt() and 0xFF
                        val second = b[1].toInt() and 0xFF
                        val third = b[2].toInt() and 0xFF
                        val isPrivate = (first == 192 && second == 168) ||
                            first == 10 ||
                            (first == 172 && second in 16..31)
                        if (isPrivate) {
                            selfIps.add(addr.hostAddress ?: "")
                            prefixes.add("$first.$second.$third")
                        }
                    }
                }
            }
        }
        return prefixes.flatMap { prefix ->
            (1..254).map { "$prefix.$it" }.filter { it !in selfIps }
        }
    }

    companion object {
        const val TAILSCALE_PACKAGE = "com.tailscale.ipn"
        private val AI_SERVICE_PORTS = setOf(8123, 8124, 8642, 8000, 8001, 8080, 8081, 11434, 1234, 3000, 5000, 7860, 18789)
        private val WORKSTATION_PORTS = setOf(22, 445, 3389)
    }
}
