package com.carrothud.app.data.ws

import com.carrothud.app.data.model.ControlState
import com.carrothud.app.data.model.CurveState
import com.carrothud.app.data.model.EgoState
import com.carrothud.app.data.model.HudTelemetryFrame
import com.carrothud.app.data.model.LaneLineData
import com.carrothud.app.data.model.ModelGeometry
import com.carrothud.app.data.model.NaviState
import com.carrothud.app.data.model.NoaState
import com.carrothud.app.data.model.RoadEdgeData
import com.carrothud.app.data.model.SpeedCameraState
import com.carrothud.app.data.model.TrackedObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.cos
import kotlin.math.sin

enum class WsStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DEMO,
}

data class HudConnectionState(
    val status: WsStatus = WsStatus.DISCONNECTED,
    val url: String = DEFAULT_WS_URL,
    val hostLabel: String = "",
    val rttMs: Int = -1,
    val rxHz: Float = 0f,
    val lastError: String? = null,
    val latestFrame: HudTelemetryFrame = HudTelemetryFrame(),
) {
    companion object {
        const val DEFAULT_WS_URL =
            "ws://192.168.43.1:7000/ws/compact_state?services=${CompactStateDecoder.COMPACT_SERVICES_QUERY}"
    }
}

class HudWebSocketClient(
    private val onFrame: (HudTelemetryFrame) -> Unit,
    private val onConnected: ((String) -> Unit)? = null,
    private val onDisconnected: (() -> Unit)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }
    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(HudConnectionState())
    val state: StateFlow<HudConnectionState> = _state.asStateFlow()

    private val socketLock = Any()
    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var targetUrl: String = HudConnectionState.DEFAULT_WS_URL
    @Volatile private var stopped: Boolean = true
    @Volatile private var demoMode: Boolean = false
    private val generation = AtomicLong(0L)

    private var reconnectJob: Job? = null
    private var pingJob: Job? = null
    private var demoJob: Job? = null

    private val compactDecoder = CompactStateDecoder()
    private var rxCountWindow = 0
    private var rxWindowStartNs = System.nanoTime()
    private var lastCompactEmitNs = 0L

    fun connect(url: String) {
        val normalized = CompactStateDecoder.normalizeUrl(url)
        // Do not churn an already-connected socket to the exact same URL!
        if (!stopped && !demoMode && normalized == targetUrl && _state.value.status == WsStatus.CONNECTED) {
            return
        }
        stopDemo()
        targetUrl = normalized
        stopped = false
        reconnectJob?.cancel()
        closeSocket()
        openSocket(attempt = 0)
    }

    fun currentTargetUrl(): String = targetUrl

    fun startBuiltInDemo() {
        stopped = true
        reconnectJob?.cancel()
        pingJob?.cancel()
        closeSocket()
        demoMode = true
        _state.value = _state.value.copy(
            status = WsStatus.DEMO,
            rttMs = 0,
            rxHz = 20f,
            lastError = null,
        )
        demoJob?.cancel()
        demoJob = scope.launch {
            val startNs = System.nanoTime()
            var seq = 0
            while (isActive && demoMode) {
                val elapsed = (System.nanoTime() - startNs) / 1e9f
                val frame = buildDemoFrame(++seq, elapsed)
                onFrame(frame)
                _state.value = _state.value.copy(latestFrame = frame)
                delay(50L)
            }
        }
    }

    fun stopDemo() {
        demoMode = false
        demoJob?.cancel()
        demoJob = null
    }

    fun sendScenario(scenario: String) {
        webSocket?.send("""{"scenario":"$scenario"}""")
    }

    fun disconnect() {
        stopped = true
        stopDemo()
        reconnectJob?.cancel()
        pingJob?.cancel()
        closeSocket()
        _state.value = _state.value.copy(status = WsStatus.DISCONNECTED, rttMs = -1, rxHz = 0f)
    }

    fun reconnectNow() {
        if (stopped || demoMode) return
        if (_state.value.status == WsStatus.CONNECTED) return
        reconnectJob?.cancel()
        closeSocket()
        openSocket(attempt = 0)
    }

    private fun closeSocket() {
        val old: WebSocket?
        synchronized(socketLock) {
            generation.incrementAndGet()
            old = webSocket
            webSocket = null
        }
        try {
            // Cancel immediately so abandoned sockets don't hang 3-4s and trigger stale callbacks
            old?.cancel()
        } catch (_: Exception) {
        }
    }

    private fun extractHostLabel(url: String): String = try {
        val uri = URI(url)
        val h = uri.host ?: url
        val p = if (uri.port > 0) ":${uri.port}" else ""
        "$h$p"
    } catch (_: Exception) {
        url
    }

    private fun openSocket(attempt: Int) {
        if (stopped) return
        val myGen = generation.incrementAndGet()
        val myUrl = targetUrl
        val hostLabel = extractHostLabel(myUrl)
        _state.value = _state.value.copy(
            status = WsStatus.CONNECTING,
            url = myUrl,
            hostLabel = hostLabel,
            lastError = if (attempt > 0) "재연결 시도 #$attempt ($hostLabel)" else null,
        )
        val req = try {
            Request.Builder().url(myUrl).build()
        } catch (e: Exception) {
            _state.value = _state.value.copy(status = WsStatus.DISCONNECTED, lastError = "잘못된 주소: ${e.message}")
            return
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                // Guard ONLY by generation counter (immune to callback-before-assignment race on fast LAN!)
                if (stopped || myGen != generation.get()) {
                    runCatching { ws.cancel() }
                    return
                }
                rxCountWindow = 0
                rxWindowStartNs = System.nanoTime()
                lastCompactEmitNs = 0L
                _state.value = _state.value.copy(
                    status = WsStatus.CONNECTED,
                    url = myUrl,
                    hostLabel = hostLabel,
                    lastError = null,
                )
                onConnected?.invoke(myUrl)
                // Only send custom JSON pingTs to Mock /ws/hud servers; port 7000 uses native WS Ping/Pong
                if (!myUrl.contains("/ws/compact_state")) {
                    startPingLoop(ws, myGen)
                }
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (stopped || myGen != generation.get()) return
                try {
                    val frame = compactDecoder.consumePacket(bytes.toByteArray()) ?: return
                    val nowNs = System.nanoTime()
                    // Cap UI/interpolator pushes to ~30Hz (33ms) even when carState streams at 60Hz
                    if (nowNs - lastCompactEmitNs < 30_000_000L) return
                    lastCompactEmitNs = nowNs
                    dispatchIncomingFrame(frame, nowNs)
                } catch (_: Exception) {
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (stopped || myGen != generation.get()) return
                if (text.contains("\"mode\":\"carrot-state-v1\"")) {
                    // Hello handshake from CarrotPilot k8 port 7000 /ws/compact_state
                    return
                }
                if (text.contains("\"pongTs\"")) {
                    try {
                        val obj = json.parseToJsonElement(text) as? JsonObject
                        val sentMs = obj?.get("pongTs")?.jsonPrimitive?.longOrNull
                        if (sentMs != null) {
                            val rtt = (System.currentTimeMillis() - sentMs).toInt().coerceIn(0, 9999)
                            _state.value = _state.value.copy(rttMs = rtt)
                        }
                    } catch (_: Exception) {
                    }
                    return
                }
                try {
                    val frame = json.decodeFromString<HudTelemetryFrame>(text)
                    dispatchIncomingFrame(frame, System.nanoTime())
                } catch (_: Exception) {
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                // CRITICAL: Ignore stale failures from previously superseded sockets!
                if (stopped || myGen != generation.get()) return
                pingJob?.cancel()
                synchronized(socketLock) {
                    if (myGen == generation.get()) webSocket = null
                }
                _state.value = _state.value.copy(
                    status = WsStatus.DISCONNECTED,
                    rttMs = -1,
                    rxHz = 0f,
                    lastError = t.message ?: "연결 실패",
                )
                onDisconnected?.invoke()
                scheduleReconnect(attempt + 1, myGen)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (stopped || myGen != generation.get()) return
                pingJob?.cancel()
                synchronized(socketLock) {
                    if (myGen == generation.get()) webSocket = null
                }
                _state.value = _state.value.copy(status = WsStatus.DISCONNECTED, rttMs = -1, rxHz = 0f)
                onDisconnected?.invoke()
                scheduleReconnect(attempt + 1, myGen)
            }
        }
        val created = okHttp.newWebSocket(req, listener)
        synchronized(socketLock) {
            if (stopped || myGen != generation.get()) {
                runCatching { created.cancel() }
            } else {
                webSocket = created
            }
        }
    }

    private fun dispatchIncomingFrame(frame: HudTelemetryFrame, nowNs: Long) {
        onFrame(frame)
        rxCountWindow++
        val dt = (nowNs - rxWindowStartNs) / 1e9f
        val hz = if (dt >= 1.0f) {
            val v = rxCountWindow / dt
            rxCountWindow = 0
            rxWindowStartNs = nowNs
            v
        } else {
            _state.value.rxHz
        }
        _state.value = _state.value.copy(latestFrame = frame, rxHz = hz)
    }

    private fun startPingLoop(ws: WebSocket, myGen: Long) {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive && !stopped && myGen == generation.get() && ws === webSocket) {
                delay(2000L)
                ws.send("""{"pingTs":${System.currentTimeMillis()}}""")
            }
        }
    }

    private fun scheduleReconnect(nextAttempt: Int, expectedGen: Long) {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            val backoffMs = (1500L * nextAttempt.coerceIn(1, 3)).coerceAtMost(4000L)
            delay(backoffMs)
            if (!stopped && expectedGen == generation.get()) openSocket(nextAttempt)
        }
    }

    private fun buildDemoFrame(seq: Int, t: Float): HudTelemetryFrame {
        val xs = listOf(0f, 2.5f, 5f, 8f, 12f, 16f, 22f, 28f, 35f, 44f, 54f, 65f, 76f, 88f, 100f)
        val curv = 0.0009f * sin(t * 0.45f)
        val vKph = 94f + 4f * sin(t * 0.4f)
        val lead1D = 30f + 5f * sin(t * 0.5f)
        val rightD = 12f + 4f * cos(t * 0.6f)
        val rearR = -8f + 2f * sin(t * 0.7f)
        val exitCycle = (t % 20f) > 10f
        fun cy(d: Float, lat: Float) = lat + 0.5f * curv * d * d

        return HudTelemetryFrame(
            v = 1,
            seq = seq,
            tsMs = System.currentTimeMillis(),
            source = "mock",
            ego = EgoState(
                vEgoMs = vKph / 3.6f,
                vEgoKph = vKph,
                vCruiseKph = 100f,
                steerAngleDeg = curv * 12000f,
                aEgoMs2 = 0.3f * cos(t * 0.4f),
                gear = "D",
                rightBlinker = exitCycle,
                rightBlindspot = rearR > -10f,
                gapLevel = 2,
            ),
            control = ControlState(
                enabled = true,
                active = true,
                latActive = true,
                longActive = true,
                state = "enabled",
                laneChangeState = "off",
                laneChangeDir = "none",
                desire = "none",
            ),
            noa = NoaState(
                active = true,
                mode = "HIGHWAY_NOA",
                state = if (exitCycle) "RAMP_DECEL_EXIT" else "CRUISE_KEEP",
                badgeText = "고속도로 NOA",
                statusText = if (exitCycle) "출구 램프 접근 · 스무스 감속" else "고속도로 자동 순항 · 100km/h",
                vTargetKph = if (exitCycle) 72f else 100f,
                speedLimitActive = exitCycle,
            ),
            model = ModelGeometry(
                x = xs,
                pathY = xs.map { cy(it, 0f) },
                lanes = listOf(
                    LaneLineData(xs.map { cy(it, 5.25f) }, 0.78f, "solid"),
                    LaneLineData(xs.map { cy(it, 1.75f) }, 0.96f, "dashed"),
                    LaneLineData(xs.map { cy(it, -1.75f) }, 0.96f, "dashed"),
                    LaneLineData(xs.map { cy(it, -5.25f) }, 0.80f, "solid"),
                ),
                roadEdges = listOf(
                    RoadEdgeData(xs.map { cy(it, 6.0f) }, 0.25f),
                    RoadEdgeData(xs.map { cy(it, -6.0f) }, 0.28f),
                ),
            ),
            objects = listOf(
                TrackedObject(101, "lead1", "car", "frontRadar", lead1D, cy(lead1D, 0.05f), -0.9f, 0f, vKph - 3f, -0.2f, 0.99f),
                TrackedObject(102, "lead2", "truck", "frontRadar", 64f, cy(64f, 0.1f), -1.8f, 0f, vKph - 6f, -0.3f, 0.88f),
                TrackedObject(204, "left_lead", "motorcycle", "can_stock_icon", 15f, cy(15f, 3.4f), 2.4f, 0f, vKph + 8f, 0f, 0.92f),
                TrackedObject(205, "right_lead", "truck", "corner235", rightD, cy(rightD, -3.5f), 1.5f, 0f, vKph + 5f, 0f, 0.94f),
                TrackedObject(504, "left_rear", "car", "can_stock_icon", -5.2f + 1.5f * cos(t * 0.6f), 3.4f, 1.4f, 0f, vKph + 5f, 0f, 0.90f),
                TrackedObject(505, "right_rear", "car", "can_stock_icon", rearR, -3.45f, 1.2f, 0f, vKph + 4f, 0f, 0.90f),
            ),
            navi = NaviState(
                active = true,
                source = "fused",
                turnType = if (exitCycle) "exit_right" else "straight",
                distToTurnM = if (exitCycle) 380f else 1450f,
                roadName = "경부고속도로",
                tbtText = if (exitCycle) "판교IC 방면 오른쪽 출구" else "판교IC 방면 직진",
                roadLimitKph = 100,
                etaSec = 1080,
                remainDistM = 16200,
                camera = SpeedCameraState(exitCycle, if (exitCycle) "speed" else "none", 100, 320f, "고정식 과속단속 100km/h"),
                curve = CurveState(exitCycle, 65f, exitCycle),
            ),
        )
    }
}
