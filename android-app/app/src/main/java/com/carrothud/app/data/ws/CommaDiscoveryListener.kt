package com.carrothud.app.data.ws

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Dual-engine CarrotPilot `k8` auto-discovery that works reliably EVEN when TMAP / Naver / CarrotLink
 * already occupies UDP port 7705 or when Samsung Hotspot rotates DHCP client IPs:
 *
 * 1. **Passive UDP 7705 listener** (picks LAN `srcIp` over Tailscale `100.x` in beacon JSON).
 * 2. **Active Fast TCP-7000 LAN/Hotspot scanner** (ZERO UDP dependency):
 *    - First checks priority remembered LAN IPs & ARP neighbor table (`/proc/net/arp`, if readable)
 *    - Sweeps active local private `/24` hotspot (`swlan*`/`ap*`) & Wi-Fi (`wlan*`) subnets in parallel (< 2s)
 *    - Verifies port 7000 is reachable before reporting
 * 3. **Safe Tailscale Fallback (NO flip-flop!)**:
 *    - LAN/Hotspot ALWAYS takes priority; Tailscale fallback is ONLY invoked when ALL LAN probes find
 *      nothing AND the Tailscale IP responds to TCP 7000.
 *    - Discovery stops IMMEDIATELY once connected (`stop()`).
 */
class CommaDiscoveryListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _discoveredIp = MutableStateFlow<String?>(null)
    val discoveredIp: StateFlow<String?> = _discoveredIp.asStateFlow()

    private val _scanStatus = MutableStateFlow("")
    val scanStatus: StateFlow<String> = _scanStatus.asStateFlow()

    private var udpJob: Job? = null
    private var scanJob: Job? = null

    fun start(
        priorityLanIps: List<String> = emptyList(),
        fallbackTailscaleIp: String? = null,
        onHostDiscovered: ((ip: String, isTailscale: Boolean) -> Unit)? = null,
    ) {
        if (udpJob?.isActive == true || scanJob?.isActive == true) return

        // Engine 1: Passive UDP 7705 beacon listener (retries cleanly if port is momentarily busy)
        udpJob = scope.launch {
            var lastReported: String? = null
            while (isActive) {
                var socket: DatagramSocket? = null
                try {
                    socket = DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        soTimeout = 1500
                        bind(InetSocketAddress(DISCOVERY_PORT))
                    }
                    val buf = ByteArray(1024)
                    val packet = DatagramPacket(buf, buf.size)
                    while (isActive) {
                        try {
                            socket.receive(packet)
                            val text = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                            val jsonIp = parseBeaconIp(text)
                            val srcIp = packet.address?.hostAddress?.trim()
                            val lanIp = pickBestLanIp(jsonIp, srcIp)
                            if (lanIp != null) {
                                _discoveredIp.value = lanIp
                                if (lanIp != lastReported && probeTcpPort(lanIp, 7000, timeoutMs = 800)) {
                                    lastReported = lanIp
                                    _scanStatus.value = "UDP 발견: $lanIp:7000"
                                    onHostDiscovered?.invoke(lanIp, false)
                                }
                            }
                        } catch (_: SocketTimeoutException) {
                            // Keep listening while disconnected
                        } catch (_: Exception) {
                            // Ignore malformed UDP datagrams
                        }
                    }
                } catch (_: Exception) {
                    // Port 7705 occupied by TMAP/CarrotLink — Engine 2 active TCP scanner handles discovery!
                    delay(4_000L)
                } finally {
                    runCatching { socket?.close() }
                }
            }
        }

        // Engine 2: Active Fast TCP-7000 LAN / Hotspot Subnet Scanner (+ safe Tailscale fallback)
        scanJob = scope.launch {
            while (isActive) {
                // Phase A: Fast probe of priority remembered LAN IPs + ARP neighbors (< 0.4s)
                val arpIps = readArpNeighborLanIps()
                val fastCandidates = LinkedHashSet<String>()
                for (ip in priorityLanIps) {
                    val clean = ip.substringBefore(":").trim()
                    if (isPrivateLanIp(clean)) fastCandidates.add(clean)
                }
                for (ip in arpIps) fastCandidates.add(ip)

                if (fastCandidates.isNotEmpty()) {
                    _scanStatus.value = "로컬 IP 빠른 확인 중 (${fastCandidates.size}개)..."
                    val fastHit = probeFirstReachable(fastCandidates.toList(), port = 7000, timeoutMs = 450)
                    if (fastHit != null && isActive) {
                        _discoveredIp.value = fastHit
                        _scanStatus.value = "로컬 발견: $fastHit:7000"
                        onHostDiscovered?.invoke(fastHit, false)
                        delay(5_000L)
                        continue
                    }
                }

                // Phase B: Sweep active local hotspot (swlan*/ap*) & Wi-Fi (wlan*) /24 subnets in parallel (< 1.8s)
                val localIfaces = enumerateLocalPrivateIpv4Interfaces()
                var subnetHit: String? = null
                for ((ifaceName, selfIp) in localIfaces) {
                    if (!isActive) break
                    val prefix = selfIp.substringBeforeLast('.')
                    _scanStatus.value = "핫스팟/Wi-Fi 스캔 중 ($prefix.x · $ifaceName)"
                    val targets = buildSubnetScanOrder(prefix, selfIp)
                    subnetHit = probeSubnetInBatches(targets, port = 7000, batchSize = 48, timeoutMs = 320)
                    if (subnetHit != null) break
                }
                if (subnetHit != null && isActive) {
                    _discoveredIp.value = subnetHit
                    _scanStatus.value = "스캔 발견: $subnetHit:7000"
                    onHostDiscovered?.invoke(subnetHit, false)
                    delay(5_000L)
                    continue
                }

                // Phase C: Safe Tailscale fallback ONLY when ALL local LAN/hotspot scans found nothing
                val tsClean = fallbackTailscaleIp?.substringBefore(":")?.trim()
                if (!tsClean.isNullOrBlank() && isTailscaleCgnat(tsClean) && isActive) {
                    _scanStatus.value = "로컬 미발견 · Tailscale 확인 중 ($tsClean)..."
                    if (probeTcpPort(tsClean, 7000, timeoutMs = 900)) {
                        _discoveredIp.value = tsClean
                        _scanStatus.value = "Tailscale 연결 가능: $tsClean:7000"
                        onHostDiscovered?.invoke(tsClean, true)
                        delay(6_000L)
                        continue
                    }
                }

                _scanStatus.value = "Comma 대기 중 (핫스팟/Wi-Fi 재탐색 예정)"
                delay(4_500L)
            }
        }
    }

    fun stop() {
        udpJob?.cancel()
        udpJob = null
        scanJob?.cancel()
        scanJob = null
    }

    private suspend fun probeFirstReachable(
        ips: List<String>,
        port: Int,
        timeoutMs: Int,
    ): String? = coroutineScope {
        val jobs = ips.map { ip ->
            async(Dispatchers.IO) {
                if (probeTcpPort(ip, port, timeoutMs)) ip else null
            }
        }
        jobs.awaitAll().firstOrNull { it != null }
    }

    private suspend fun probeSubnetInBatches(
        ips: List<String>,
        port: Int,
        batchSize: Int,
        timeoutMs: Int,
    ): String? {
        var idx = 0
        while (idx < ips.size) {
            val end = (idx + batchSize).coerceAtMost(ips.size)
            val batch = ips.subList(idx, end)
            val hit = probeFirstReachable(batch, port, timeoutMs)
            if (hit != null) return hit
            idx = end
        }
        return null
    }

    companion object {
        const val DISCOVERY_PORT = 7705

        internal fun isTailscaleCgnat(ip: String): Boolean {
            val parts = ip.split(".")
            if (parts.size != 4) return false
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            return a == 100 && b in 64..127
        }

        internal fun isPrivateLanIp(ip: String): Boolean {
            val parts = ip.split(".")
            if (parts.size != 4) return false
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            val c = parts[2].toIntOrNull() ?: return false
            val d = parts[3].toIntOrNull() ?: return false
            if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
            return when {
                a == 192 && b == 168 -> true
                a == 172 && b in 16..31 -> true
                a == 10 -> true
                else -> false
            }
        }

        /**
         * Selects a reachable RFC1918 LAN IP from `(jsonIp, srcIp)`, ignoring Tailscale `100.64.0.0/10`
         * and loopback `127.x.x.x`. If Comma 4 put its Tailscale IP in JSON while broadcasting over
         * Wi-Fi/hotspot, `srcIp` is STILL the reachable Wi-Fi/hotspot IP!
         */
        internal fun pickBestLanIp(jsonIp: String?, srcIp: String?): String? {
            if (!jsonIp.isNullOrBlank() && isPrivateLanIp(jsonIp)) return jsonIp
            if (!srcIp.isNullOrBlank() && isPrivateLanIp(srcIp)) return srcIp
            return null
        }

        internal fun parseBeaconIp(raw: String): String? {
            if (!raw.startsWith("{")) return null
            return runCatching {
                val obj = JSONObject(raw)
                obj.optString("ip", "").trim().takeIf { it.isNotEmpty() && !it.startsWith("127.") }
            }.getOrNull()
        }

        /**
         * Enumerates active local private IPv4 interfaces, prioritizing Android/Samsung hotspot APs
         * (`swlan*`, `ap*`, `rndis*`) ahead of regular Wi-Fi (`wlan*`) and excluding VPN/Tailscale tunnels.
         */
        internal fun enumerateLocalPrivateIpv4Interfaces(): List<Pair<String, String>> {
            val found = ArrayList<Pair<String, String>>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val name = nif.name.lowercase()
                    if (name.startsWith("tun") || name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("v4-")) {
                        continue
                    }
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress?.trim() ?: continue
                            if (isPrivateLanIp(ip)) {
                                found.add(name to ip)
                            }
                        }
                    }
                }
            }
            return found
                .distinctBy { it.second.substringBeforeLast('.') }
                .sortedBy { (name, _) ->
                    when {
                        name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("softap") -> 0
                        name.startsWith("rndis") || name.startsWith("usb") -> 1
                        name.startsWith("wlan") -> 2
                        else -> 3
                    }
                }
        }

        internal fun readArpNeighborLanIps(): List<String> {
            val out = ArrayList<String>()
            runCatching {
                val f = File("/proc/net/arp")
                if (!f.canRead()) return out
                f.readLines().drop(1).forEach { line ->
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.size >= 4) {
                        val ip = cols[0]
                        val flags = cols[2]
                        if (flags != "0x0" && isPrivateLanIp(ip)) {
                            out.add(ip)
                        }
                    }
                }
            }
            return out.distinct()
        }

        internal fun buildSubnetScanOrder(prefix: String, selfIp: String): List<String> {
            val selfLast = selfIp.substringAfterLast('.').toIntOrNull() ?: -1
            val out = ArrayList<String>(254)
            // Probe common DHCP starting ranges first (.1, .2..254) skipping self
            for (host in 1..254) {
                if (host == selfLast) continue
                out.add("$prefix.$host")
            }
            return out
        }

        fun probeTcpPort(host: String, port: Int, timeoutMs: Int = 800): Boolean {
            return runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), timeoutMs)
                    true
                }
            }.getOrDefault(false)
        }
    }
}
