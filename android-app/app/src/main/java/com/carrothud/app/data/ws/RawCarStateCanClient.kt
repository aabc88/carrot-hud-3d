package com.carrothud.app.data.ws

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class DecodedStockDisplayIcon(
    val zone: Int,              // 0=FF, 1=FF_ALT, 2=LF, 3=RF, 4=LR, 5=RR
    val code: Int,              // raw DBC icon code
    val kind: String,           // "unknown" | "car" | "truck" | "person" | "bicycle" | "motorcycle" | "cone"
    val forwardDm: Int,         // raw decimeters from CAN
    val lateralDm: Int,         // raw decimeters from CAN
    val dRel: Float,            // HUD +X forward (meters; negative for rear zones 4 & 5)
    val yRel: Float,            // HUD +Y left (meters; +left, -right)
    val isRear: Boolean,        // true for zones 4 (LR) & 5 (RR)
    val isSaturated: Boolean,   // true when FF >= 200m or LR/RR >= 24.9m
)

data class RawCanCarStateSnapshot(
    val updatedAtMs: Long = 0L,
    val receivedMonoTime: Long = 0L,
    val leftValid: Boolean = false,
    val rightValid: Boolean = false,
    val leftPositionM: Float = 0f,     // openpilot +right convention (negative = left of car)
    val rightPositionM: Float = 0f,    // openpilot +right convention (positive = right of car)
    val leftQuality: Int = 0,
    val rightQuality: Int = 0,
    val leftLaneLine: Int = 0,         // CAN CAM_0x362 color*10 + type
    val rightLaneLine: Int = 0,
    val vehicleNaviJunctionLane: Int = 0, // 1-indexed CAN 0x094/0x4B7 junction lane (0 = unknown)
    val stockDisplayIconMonoTime: Long = 0L,
    val stockDisplayIconAgeMs: Int = 0,
    val stockDisplayIcons: List<DecodedStockDisplayIcon> = emptyList(),
)

/**
 * Lightweight background client connecting to Comma 4's existing port 7000 `/ws/raw/carState`
 * WebSocket to decode pure-CAN lane position fields not included in `/ws/compact_state`:
 *   - `carState.stockLaneGeometry` (K8 PE CAN `CCNC_0x1B5` millimeter-accurate left/right lane pos)
 *   - `carState.vehicleNaviJunctionLane` (CAN `0x094/0x4B7` 1-indexed lane number)
 *   - `carState.leftLaneLine` / `carState.rightLaneLine` (CAN `CAM_0x362` lane color/type)
 *
 * Uses a zero-dependency, bounds-checked pure-Kotlin Cap'n Proto wire reader (single & multi-segment)
 * verified directly against `k8-base/openpilot/cereal/log.capnp` & `car.capnp`.
 * Requires ZERO changes or scripts on Comma 4.
 */
class RawCarStateCanClient {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val _snapshot = MutableStateFlow(RawCanCarStateSnapshot())
    val snapshot: StateFlow<RawCanCarStateSnapshot> = _snapshot.asStateFlow()

    private val socketLock = Any()
    @Volatile private var activeUrl: String? = null
    @Volatile private var ws: WebSocket? = null
    @Volatile private var stopped: Boolean = true
    private val generation = AtomicLong(0L)
    private var reconnectJob: Job? = null

    fun startForWsUrl(wsUrl: String) {
        val rawUrl = deriveRawCarStateUrl(wsUrl)
        if (rawUrl == null) {
            stop()
            return
        }
        if (rawUrl == activeUrl && !stopped) return
        stop()
        activeUrl = rawUrl
        stopped = false
        connectNow(rawUrl)
    }

    fun stop() {
        stopped = true
        activeUrl = null
        reconnectJob?.cancel()
        reconnectJob = null
        val old: WebSocket?
        synchronized(socketLock) {
            generation.incrementAndGet()
            old = ws
            ws = null
        }
        runCatching { old?.cancel() }
    }

    private fun connectNow(url: String) {
        if (stopped) return
        val myGen = generation.incrementAndGet()
        val req = Request.Builder().url(url).build()
        val created = http.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (stopped || myGen != generation.get()) return
                val decoded = decodeEventCarState(bytes.toByteArray(), System.currentTimeMillis())
                if (decoded != null) {
                    _snapshot.value = decoded
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!stopped && myGen == generation.get() && activeUrl == url) scheduleReconnect(url, myGen)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!stopped && myGen == generation.get() && activeUrl == url) scheduleReconnect(url, myGen)
            }
        })
        synchronized(socketLock) {
            if (stopped || myGen != generation.get()) {
                runCatching { created.cancel() }
            } else {
                ws = created
            }
        }
    }

    private fun scheduleReconnect(url: String, expectedGen: Long) {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(3_000L)
            if (!stopped && expectedGen == generation.get() && activeUrl == url) {
                connectNow(url)
            }
        }
    }

    companion object {
        private const val EVENT_CARSTATE_DISCRIMINANT = 21
        private const val CARSTATE_PTR_STOCK_DISPLAY_ICONS = 13
        private const val CARSTATE_PTR_STOCK_LANE_GEOMETRY = 15
        private const val CARSTATE_OFF_LEFT_LANE_LINE = 122    // int16 offset 61 * 2
        private const val CARSTATE_OFF_RIGHT_LANE_LINE = 124   // int16 offset 62 * 2
        private const val CARSTATE_OFF_JUNCTION_LANE = 209     // uint8 offset 209
        private const val CARSTATE_OFF_STOCK_ICON_MONO_TIME = 216 // uint64 offset 27 * 8
        private const val CARSTATE_OFF_STOCK_ICON_AGE_MS = 224    // uint16 offset 112 * 2

        private val STOCK_ICON_KINDS = arrayOf(
            "unknown",    // 0
            "car",        // 1
            "truck",      // 2
            "person",     // 3
            "bicycle",    // 4
            "motorcycle", // 5
            "cone",       // 6
        )

        private data class CapnpStructListRef(
            val segIdx: Int,
            val firstElemByteOff: Int,
            val elemCount: Int,
            val elemDataBytes: Int,
            val elemStrideBytes: Int,
        )

        internal fun buildDecodedStockIcon(
            zone: Int,
            code: Int,
            kindEnum: Int,
            forwardDm: Int,
            lateralDm: Int,
        ): DecodedStockDisplayIcon {
            val kind = STOCK_ICON_KINDS.getOrElse(kindEnum) { "unknown" }
            val rawForwardM = forwardDm * 0.1f
            val rawLatM = lateralDm * 0.1f
            val isRear = zone == 4 || zone == 5
            val isSaturated = when (zone) {
                0, 1 -> rawForwardM >= 200f || rawForwardM <= 0.05f
                2, 3 -> rawForwardM >= 200f
                4, 5 -> rawForwardM >= 24.9f
                else -> true
            }
            val dRel = if (isRear) -rawForwardM else rawForwardM
            val yRel = when (zone) {
                0, 1 -> {
                    // FF_LATERAL is 7-bit signed two's complement packed into unsigned [0..12.7m] (+right)
                    val signedRightM = if (rawLatM >= 6.4f) rawLatM - 12.8f else rawLatM
                    -signedRightM // HUD convention: +Y = left
                }
                2, 4 -> if (rawLatM >= 0.1f) rawLatM else 3.2f   // Left Front / Left Rear (+Y left)
                3, 5 -> if (rawLatM >= 0.1f) -rawLatM else -3.2f // Right Front / Right Rear (-Y right)
                else -> 0f
            }
            return DecodedStockDisplayIcon(
                zone = zone,
                code = code,
                kind = kind,
                forwardDm = forwardDm,
                lateralDm = lateralDm,
                dRel = dRel,
                yRel = yRel,
                isRear = isRear,
                isSaturated = isSaturated,
            )
        }

        fun deriveRawCarStateUrl(wsUrl: String): String? {
            val trimmed = wsUrl.trim()
            if (trimmed.isEmpty() || trimmed.equals("demo", ignoreCase = true)) return null
            val normalized = CompactStateDecoder.normalizeUrl(trimmed)
            if (!normalized.contains("/ws/compact_state")) return null
            return try {
                val uri = URI(normalized)
                val host = uri.host ?: return null
                if (host == "127.0.0.1" || host.equals("localhost", ignoreCase = true)) return null
                val scheme = if (uri.scheme == "wss") "wss" else "ws"
                val port = if (uri.port > 0) uri.port else 7000
                "$scheme://$host:$port/ws/raw/carState"
            } catch (_: Exception) {
                null
            }
        }

        private data class CapnpStructRef(
            val segIdx: Int,
            val dataByteOff: Int,
            val dataBytes: Int,
            val ptrByteOff: Int,
            val ptrCount: Int,
        )

        /**
         * Pure-Kotlin Cap'n Proto wire decoder for `cereal.Event` containing `carState`.
         * Handles single-segment, multi-segment, and far pointers safely with full bounds checks.
         */
        fun decodeEventCarState(
            bytes: ByteArray,
            nowMs: Long = System.currentTimeMillis(),
        ): RawCanCarStateSnapshot? {
            if (bytes.size < 16) return null
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

            val segCount = (bb.getInt(0) and 0x7FFFFFFF) + 1
            if (segCount <= 0 || segCount > 32) return null
            val tableWords = (segCount + 2) / 2 // header padded to 8-byte word boundary
            val firstSegStart = tableWords * 8
            if (firstSegStart > bytes.size) return null

            val segStarts = IntArray(segCount)
            val segEnds = IntArray(segCount)
            var cursor = firstSegStart
            for (i in 0 until segCount) {
                val segWords = bb.getInt(4 + i * 4)
                if (segWords < 0 || segWords > 1_000_000) return null
                val segBytes = segWords * 8
                if (cursor + segBytes > bytes.size) return null
                segStarts[i] = cursor
                segEnds[i] = cursor + segBytes
                cursor += segBytes
            }

            fun resolveStructPtr(segIdx: Int, ptrByteOff: Int): CapnpStructRef? {
                if (segIdx !in 0 until segCount) return null
                if (ptrByteOff < segStarts[segIdx] || ptrByteOff + 8 > segEnds[segIdx]) return null
                val raw = bb.getLong(ptrByteOff)
                if (raw == 0L) return null
                val ptrType = (raw and 0x3L).toInt()
                return when (ptrType) {
                    0 -> { // Struct pointer
                        // Signed 30-bit word offset in bits [2..31]
                        val signedOffWords = (raw.toInt() shr 2)
                        val dataWords = ((raw ushr 32) and 0xFFFFL).toInt()
                        val ptrCount = ((raw ushr 48) and 0xFFFFL).toInt()
                        val targetDataOff = ptrByteOff + 8 + signedOffWords * 8
                        val dataBytes = dataWords * 8
                        val targetPtrOff = targetDataOff + dataBytes
                        val totalEnd = targetPtrOff + ptrCount * 8
                        if (targetDataOff < segStarts[segIdx] || totalEnd > segEnds[segIdx]) return null
                        CapnpStructRef(segIdx, targetDataOff, dataBytes, targetPtrOff, ptrCount)
                    }
                    2 -> { // Far pointer (inter-segment)
                        val doubleFar = ((raw ushr 2) and 0x1L) != 0L
                        val targetWordOff = ((raw ushr 3) and 0x1FFFFFFFL).toInt()
                        val targetSeg = ((raw ushr 32) and 0xFFFFFFFFL).toInt()
                        if (targetSeg !in 0 until segCount) return null
                        val landingOff = segStarts[targetSeg] + targetWordOff * 8
                        if (doubleFar) {
                            if (landingOff + 16 > segEnds[targetSeg]) return null
                            val pad1 = bb.getLong(landingOff)
                            val pad2 = bb.getLong(landingOff + 8)
                            val finalSeg = ((pad1 ushr 32) and 0xFFFFFFFFL).toInt()
                            val finalWordOff = ((pad1 ushr 3) and 0x1FFFFFFFL).toInt()
                            val dataWords = ((pad2 ushr 32) and 0xFFFFL).toInt()
                            val ptrCount = ((pad2 ushr 48) and 0xFFFFL).toInt()
                            if (finalSeg !in 0 until segCount) return null
                            val dataOff = segStarts[finalSeg] + finalWordOff * 8
                            val dataBytes = dataWords * 8
                            val ptrOff = dataOff + dataBytes
                            if (dataOff < segStarts[finalSeg] || ptrOff + ptrCount * 8 > segEnds[finalSeg]) return null
                            CapnpStructRef(finalSeg, dataOff, dataBytes, ptrOff, ptrCount)
                        } else {
                            resolveStructPtr(targetSeg, landingOff)
                        }
                    }
                    else -> null
                }
            }

            fun resolveStructListPtr(segIdx: Int, ptrByteOff: Int): CapnpStructListRef? {
                if (segIdx !in 0 until segCount) return null
                if (ptrByteOff < segStarts[segIdx] || ptrByteOff + 8 > segEnds[segIdx]) return null
                val raw = bb.getLong(ptrByteOff)
                if (raw == 0L) return null
                val ptrType = (raw and 0x3L).toInt()
                return when (ptrType) {
                    1 -> { // List pointer
                        val signedOffWords = (raw.toInt() shr 2)
                        val elemSizeCode = ((raw ushr 32) and 0x7L).toInt()
                        if (elemSizeCode != 7) return null // Composite struct list required for List(Struct)
                        val totalWords = ((raw ushr 35) and 0x1FFFFFFFL).toInt()
                        val tagOff = ptrByteOff + 8 + signedOffWords * 8
                        val listEnd = tagOff + 8 + totalWords * 8
                        if (tagOff < segStarts[segIdx] || listEnd > segEnds[segIdx]) return null
                        val tag = bb.getLong(tagOff)
                        if ((tag and 0x3L) != 0L) return null
                        val elemCount = ((tag ushr 2) and 0x3FFFFFFFL).toInt()
                        val elemDataWords = ((tag ushr 32) and 0xFFFFL).toInt()
                        val elemPtrWords = ((tag ushr 48) and 0xFFFFL).toInt()
                        val strideBytes = (elemDataWords + elemPtrWords) * 8
                        if (elemCount < 0 || elemCount > 64 || strideBytes <= 0) return null
                        if (tagOff + 8 + elemCount.toLong() * strideBytes > listEnd) return null
                        CapnpStructListRef(segIdx, tagOff + 8, elemCount, elemDataWords * 8, strideBytes)
                    }
                    2 -> { // Far pointer (inter-segment)
                        val doubleFar = ((raw ushr 2) and 0x1L) != 0L
                        val targetWordOff = ((raw ushr 3) and 0x1FFFFFFFL).toInt()
                        val targetSeg = ((raw ushr 32) and 0xFFFFFFFFL).toInt()
                        if (targetSeg !in 0 until segCount) return null
                        val landingOff = segStarts[targetSeg] + targetWordOff * 8
                        if (doubleFar) {
                            if (landingOff + 16 > segEnds[targetSeg]) return null
                            val pad1 = bb.getLong(landingOff)
                            val pad2 = bb.getLong(landingOff + 8)
                            val finalSeg = ((pad1 ushr 32) and 0xFFFFFFFFL).toInt()
                            val finalWordOff = ((pad1 ushr 3) and 0x1FFFFFFFL).toInt()
                            val elemSizeCode = ((pad2 ushr 32) and 0x7L).toInt()
                            if (elemSizeCode != 7 || finalSeg !in 0 until segCount) return null
                            val totalWords = ((pad2 ushr 35) and 0x1FFFFFFFL).toInt()
                            val tagOff = segStarts[finalSeg] + finalWordOff * 8
                            val listEnd = tagOff + 8 + totalWords * 8
                            if (tagOff < segStarts[finalSeg] || listEnd > segEnds[finalSeg]) return null
                            val tag = bb.getLong(tagOff)
                            if ((tag and 0x3L) != 0L) return null
                            val elemCount = ((tag ushr 2) and 0x3FFFFFFFL).toInt()
                            val elemDataWords = ((tag ushr 32) and 0xFFFFL).toInt()
                            val elemPtrWords = ((tag ushr 48) and 0xFFFFL).toInt()
                            val strideBytes = (elemDataWords + elemPtrWords) * 8
                            if (elemCount < 0 || elemCount > 64 || strideBytes <= 0) return null
                            if (tagOff + 8 + elemCount.toLong() * strideBytes > listEnd) return null
                            CapnpStructListRef(finalSeg, tagOff + 8, elemCount, elemDataWords * 8, strideBytes)
                        } else {
                            resolveStructListPtr(targetSeg, landingOff)
                        }
                    }
                    else -> null
                }
            }

            // 1. Root pointer at word 0 of segment 0 -> Event struct
            val eventRef = resolveStructPtr(0, segStarts[0]) ?: return null
            if (eventRef.dataBytes < 10 || eventRef.ptrCount < 1) return null
            // Event union discriminant is u16 at data byte 8 (after logMonoTime u64)
            val which = bb.getShort(eventRef.dataByteOff + 8).toInt() and 0xFFFF
            if (which != EVENT_CARSTATE_DISCRIMINANT) return null

            // 2. Follow Event pointer 0 -> CarState struct
            val csRef = resolveStructPtr(eventRef.segIdx, eventRef.ptrByteOff) ?: return null
            val leftLaneLine = if (csRef.dataBytes >= CARSTATE_OFF_LEFT_LANE_LINE + 2) {
                bb.getShort(csRef.dataByteOff + CARSTATE_OFF_LEFT_LANE_LINE).toInt()
            } else 0
            val rightLaneLine = if (csRef.dataBytes >= CARSTATE_OFF_RIGHT_LANE_LINE + 2) {
                bb.getShort(csRef.dataByteOff + CARSTATE_OFF_RIGHT_LANE_LINE).toInt()
            } else 0
            val junctionLane = if (csRef.dataBytes >= CARSTATE_OFF_JUNCTION_LANE + 1) {
                bb.get(csRef.dataByteOff + CARSTATE_OFF_JUNCTION_LANE).toInt() and 0xFF
            } else 0

            // 3. Follow CarState pointer 13 -> List(StockDisplayIcon) (`CCNC_0x162` 6-zone object shapes/positions)
            val iconMonoTime = if (csRef.dataBytes >= CARSTATE_OFF_STOCK_ICON_MONO_TIME + 8) {
                bb.getLong(csRef.dataByteOff + CARSTATE_OFF_STOCK_ICON_MONO_TIME)
            } else 0L
            val iconAgeMs = if (csRef.dataBytes >= CARSTATE_OFF_STOCK_ICON_AGE_MS + 2) {
                bb.getShort(csRef.dataByteOff + CARSTATE_OFF_STOCK_ICON_AGE_MS).toInt() and 0xFFFF
            } else 0
            val icons = ArrayList<DecodedStockDisplayIcon>(6)
            if (iconMonoTime > 0L && csRef.ptrCount > CARSTATE_PTR_STOCK_DISPLAY_ICONS) {
                val iconsPtrOff = csRef.ptrByteOff + CARSTATE_PTR_STOCK_DISPLAY_ICONS * 8
                val listRef = resolveStructListPtr(csRef.segIdx, iconsPtrOff)
                if (listRef != null && listRef.elemDataBytes >= 8) {
                    for (i in 0 until listRef.elemCount) {
                        val eo = listRef.firstElemByteOff + i * listRef.elemStrideBytes
                        val zone = bb.get(eo).toInt() and 0xFF
                        val code = bb.get(eo + 1).toInt() and 0xFF
                        val forwardDm = bb.getShort(eo + 2).toInt() and 0xFFFF
                        val lateralDm = bb.getShort(eo + 4).toInt() and 0xFFFF
                        val kindEnum = bb.getShort(eo + 6).toInt() and 0xFFFF
                        icons.add(buildDecodedStockIcon(zone, code, kindEnum, forwardDm, lateralDm))
                    }
                }
            }

            // 4. Follow CarState pointer 15 -> StockLaneGeometry struct (optional on older builds)
            var monoTime = 0L
            var leftValid = false
            var rightValid = false
            var leftPosM = 0f
            var rightPosM = 0f
            var leftQual = 0
            var rightQual = 0

            if (csRef.ptrCount > CARSTATE_PTR_STOCK_LANE_GEOMETRY) {
                val slgPtrOff = csRef.ptrByteOff + CARSTATE_PTR_STOCK_LANE_GEOMETRY * 8
                val slgRef = resolveStructPtr(csRef.segIdx, slgPtrOff)
                if (slgRef != null && slgRef.dataBytes >= 20) {
                    val d = slgRef.dataByteOff
                    monoTime = bb.getLong(d)
                    val flags = bb.get(d + 8).toInt() and 0xFF
                    leftValid = (flags and 0x01) != 0
                    rightValid = (flags and 0x02) != 0
                    leftQual = bb.get(d + 9).toInt() and 0xFF
                    rightQual = bb.get(d + 10).toInt() and 0xFF
                    val lp = bb.getFloat(d + 12)
                    val rp = bb.getFloat(d + 16)
                    if (lp.isFinite()) leftPosM = lp else leftValid = false
                    if (rp.isFinite()) rightPosM = rp else rightValid = false
                }
            }

            return RawCanCarStateSnapshot(
                updatedAtMs = nowMs,
                receivedMonoTime = monoTime,
                leftValid = leftValid && monoTime > 0L,
                rightValid = rightValid && monoTime > 0L,
                leftPositionM = leftPosM,
                rightPositionM = rightPosM,
                leftQuality = leftQual,
                rightQuality = rightQual,
                leftLaneLine = leftLaneLine,
                rightLaneLine = rightLaneLine,
                vehicleNaviJunctionLane = junctionLane,
                stockDisplayIconMonoTime = iconMonoTime,
                stockDisplayIconAgeMs = iconAgeMs,
                stockDisplayIcons = icons,
            )
        }
    }
}
