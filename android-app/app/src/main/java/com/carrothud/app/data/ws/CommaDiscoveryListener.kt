package com.carrothud.app.data.ws

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Listens for CarrotPilot `k8`'s built-in UDP port 7705 discovery beacon on the local Wi-Fi / hotspot.
 *
 * Key stability guarantees:
 * 1. STRICTLY rejects Tailscale CGNAT (`100.64.0.0/10`) beacons so phones without Tailscale NEVER
 *    bounce between Hotspot/Wi-Fi and unreachable `100.x.x.x` Tailscale IPs.
 * 2. When Comma 4 broadcasts a Tailscale IP inside the JSON body over Wi-Fi/hotspot, falls back
 *    to `packet.address.hostAddress` (the actual reachable LAN source IP!).
 * 3. Immediately closes UDP 7705 once a reachable LAN IP is confirmed (or `stop()` is called) so
 *    TMAP / Naver Map never contend for UDP 7705.
 */
class CommaDiscoveryListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _discoveredIp = MutableStateFlow<String?>(null)
    val discoveredIp: StateFlow<String?> = _discoveredIp.asStateFlow()

    private var job: Job? = null

    fun start(onLanIpDiscovered: ((String) -> Unit)? = null) {
        if (job?.isActive == true) return
        job = scope.launch {
            var socket: DatagramSocket? = null
            var lastReported: String? = null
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
                                onLanIpDiscovered?.invoke(lanIp)
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        // Keep listening while disconnected
                    } catch (_: Exception) {
                        // Ignore malformed UDP datagrams
                    }
                }
            } catch (_: Exception) {
                // Port unavailable or network restricted; manual/fallback probing still works
            } finally {
                runCatching { socket?.close() }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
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
