package com.carrothud.app

import android.content.Context
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.carrothud.app.data.interp.TelemetryInterpolator
import com.carrothud.app.data.model.CanLanePositionState
import com.carrothud.app.data.model.HudTelemetryFrame
import com.carrothud.app.data.ws.CanSurroundObjectFusion
import com.carrothud.app.data.ws.CarrotNavi7714Poller
import com.carrothud.app.data.ws.CommaDiscoveryListener
import com.carrothud.app.data.ws.HudWebSocketClient
import com.carrothud.app.data.ws.RawCarStateCanClient
import com.carrothud.app.data.ws.WsStatus
import com.carrothud.app.gl.BirdEyeGlSurfaceView
import com.carrothud.app.gl.CameraPreset
import com.carrothud.app.gl.ProjectedObjectLabel
import com.carrothud.app.navi.NaverNaviRepository
import com.carrothud.app.navi.NavigationFusionEngine
import com.carrothud.app.ui.BlindspotEdgeOverlay
import com.carrothud.app.ui.CameraViewFab
import com.carrothud.app.ui.CompactBottomDashboardDock
import com.carrothud.app.ui.HudColors
import com.carrothud.app.ui.HudLayoutMetrics
import com.carrothud.app.ui.HudLayoutMode
import com.carrothud.app.ui.HudSettingsDialog
import com.carrothud.app.ui.SettingsFab
import com.carrothud.app.ui.SpeedClusterOverlay
import com.carrothud.app.ui.StatusBarOverlay
import com.carrothud.app.ui.TbtCardOverlay
import com.carrothud.app.ui.VerticalAccelGauge
import com.carrothud.app.update.AppUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.net.URI
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val interpolator = TelemetryInterpolator()
    private val projectedLabels = MutableStateFlow<List<ProjectedObjectLabel>>(emptyList())
    private val fusedFrameFlow = MutableStateFlow(HudTelemetryFrame())
    private val discoveryListener = CommaDiscoveryListener()
    private val poller7714 = CarrotNavi7714Poller()
    private val rawCanClient = RawCarStateCanClient()
    private val surroundObjectFusion = CanSurroundObjectFusion()
    private val appUpdater = AppUpdater()

    @Volatile private var enableNotifFallback: Boolean = true
    @Volatile private var autoLanMode: Boolean = true
    private var restartDiscoveryJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private lateinit var wsClient: HudWebSocketClient

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateSystemBarsForWindowMode()

        val prefs = getSharedPreferences("carrot_hud_prefs", MODE_PRIVATE)
        autoLanMode = prefs.getBoolean("auto_lan_mode", true)
        val initialScale = prefs.getFloat("ui_scale_mul", 1.0f).coerceIn(0.75f, 1.35f)
        val initialBottomMargin = prefs.getInt("bottom_safe_margin_dp", 0).coerceIn(0, 48)
        val rawSavedUpdateUrl = prefs.getString("ota_update_url", null)
        val initialUpdateUrl = AppUpdater.migrateLegacyUpdateUrl(rawSavedUpdateUrl)
        if (initialUpdateUrl != rawSavedUpdateUrl) {
            prefs.edit().putString("ota_update_url", initialUpdateUrl).apply()
        }
        // Silent background OTA check on boot (never shows error if offline; highlights Settings when new version exists)
        appUpdater.checkForUpdate(
            rawUrl = initialUpdateUrl,
            currentVersionCode = BuildConfig.VERSION_CODE,
            currentVersionName = BuildConfig.VERSION_NAME,
            silent = true,
        )

        wsClient = HudWebSocketClient(
            onFrame = { rawFrame ->
                val fused = NavigationFusionEngine.fuse(
                    frame = rawFrame,
                    naver = NaverNaviRepository.snapshot.value,
                    enableNotificationFallback = enableNotifFallback,
                    extra7714 = poller7714.extra.value,
                    rawCan = rawCanClient.snapshot.value,
                    surroundFusion = surroundObjectFusion,
                )
                fusedFrameFlow.value = fused
                interpolator.pushFrame(fused)
            },
            onConnected = { connectedUrl ->
                // Lock onto verified working endpoint and immediately free UDP 7705 for TMAP/Naver!
                restartDiscoveryJob?.cancel()
                discoveryListener.stop()
                val hostPort = extractHostPort(connectedUrl)
                if (hostPort != null) {
                    val ed = prefs.edit().putString("last_working_ws_url", hostPort)
                    val host = hostPort.substringBefore(":")
                    if (CommaDiscoveryListener.isPrivateLanIp(host)) {
                        ed.putString("last_lan_ws_url", hostPort)
                    } else if (CommaDiscoveryListener.isTailscaleCgnat(host)) {
                        ed.putString("last_tailscale_ws_url", hostPort)
                    }
                    ed.apply()
                }
            },
            onDisconnected = {
                // Only restart UDP 7705 LAN discovery if in auto LAN mode and still disconnected after 2.5s
                if (autoLanMode) {
                    restartDiscoveryJob?.cancel()
                    restartDiscoveryJob = activityScope.launch {
                        delay(2_500L)
                        val st = wsClient.state.value
                        if (autoLanMode && st.status != WsStatus.CONNECTED && st.status != WsStatus.DEMO) {
                            startLanDiscovery()
                        }
                    }
                }
            },
        )

        val intentWsUrl = intent?.getStringExtra("ws_url")?.trim()
        val bootTarget = resolveBootUrl(intentWsUrl, prefs)
        if (!intentWsUrl.isNullOrEmpty()) {
            val host = intentWsUrl.substringBefore(":").removePrefix("ws://").removePrefix("wss://")
            if (CommaDiscoveryListener.isPrivateLanIp(host)) {
                prefs.edit().putString("last_lan_ws_url", intentWsUrl).apply()
            }
        }
        connectAll(bootTarget)

        // Start dual-engine LAN/hotspot auto-discovery (UDP 7705 + fast TCP-7000 subnet scan; stops on connect!)
        if (autoLanMode) {
            startLanDiscovery()
        }
        registerNetworkChangeCallback()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                CarrotHudMainScreen(
                    wsClient = wsClient,
                    interpolator = interpolator,
                    fusedFrameFlow = fusedFrameFlow,
                    labelsFlow = projectedLabels,
                    discoveredIpFlow = discoveryListener.discoveredIp,
                    scanStatusFlow = discoveryListener.scanStatus,
                    appUpdater = appUpdater,
                    initialAutoLanMode = autoLanMode,
                    onAutoLanModeChanged = { enabled ->
                        autoLanMode = enabled
                        prefs.edit().putBoolean("auto_lan_mode", enabled).apply()
                        if (enabled) {
                            startLanDiscovery()
                        } else {
                            restartDiscoveryJob?.cancel()
                            discoveryListener.stop()
                        }
                    },
                    onRescanLan = {
                        discoveryListener.stop()
                        startLanDiscovery()
                    },
                    initialUiScale = initialScale,
                    onSaveUiScale = { prefs.edit().putFloat("ui_scale_mul", it).apply() },
                    initialBottomMarginDp = initialBottomMargin,
                    onSaveBottomMarginDp = { prefs.edit().putInt("bottom_safe_margin_dp", it).apply() },
                    initialNotifFallback = enableNotifFallback,
                    onNotifFallbackChanged = { enableNotifFallback = it },
                    initialUpdateUrl = initialUpdateUrl,
                    onSaveUpdateUrl = { prefs.edit().putString("ota_update_url", it).apply() },
                    onConnectRequest = { url, manualLock ->
                        if (manualLock) {
                            autoLanMode = false
                            prefs.edit()
                                .putBoolean("auto_lan_mode", false)
                                .putString("manual_ws_url", url)
                                .apply()
                            restartDiscoveryJob?.cancel()
                            discoveryListener.stop()
                        } else {
                            val host = url.substringBefore(":").removePrefix("ws://").removePrefix("wss://")
                            if (CommaDiscoveryListener.isPrivateLanIp(host)) {
                                prefs.edit().putString("last_lan_ws_url", url).apply()
                            }
                        }
                        connectAll(url)
                    },
                    onStopSidecars = {
                        restartDiscoveryJob?.cancel()
                        discoveryListener.stop()
                        poller7714.stop()
                        rawCanClient.stop()
                        surroundObjectFusion.reset()
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateSystemBarsForWindowMode()
        val st = wsClient.state.value
        if (st.status == WsStatus.DISCONNECTED) {
            wsClient.reconnectNow()
            if (autoLanMode) {
                discoveryListener.stop()
                startLanDiscovery()
            }
        }
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        updateSystemBarsForWindowMode()
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterNetworkChangeCallback()
        restartDiscoveryJob?.cancel()
        appUpdater.cancel()
        rawCanClient.stop()
        poller7714.stop()
        discoveryListener.stop()
        wsClient.disconnect()
    }

    private fun resolveBootUrl(intentUrl: String?, prefs: android.content.SharedPreferences): String {
        if (!intentUrl.isNullOrEmpty()) return intentUrl
        if (!autoLanMode) {
            val manual = prefs.getString("manual_ws_url", null)?.trim()
            if (!manual.isNullOrEmpty()) return manual
        }
        // In auto LAN mode: NEVER boot onto a stale Tailscale 100.x IP! Prefer last verified LAN/hotspot IP.
        val lastLan = prefs.getString("last_lan_ws_url", null)?.trim()
        if (!lastLan.isNullOrEmpty()) return lastLan
        val lastWorking = prefs.getString("last_working_ws_url", null)?.trim()
        if (!lastWorking.isNullOrEmpty()) {
            val host = lastWorking.substringBefore(":")
            if (!CommaDiscoveryListener.isTailscaleCgnat(host)) return lastWorking
        }
        return "192.168.43.1:7000"
    }

    private fun connectAll(url: String) {
        surroundObjectFusion.reset()
        wsClient.connect(url)
        poller7714.startForWsUrl(url)
        rawCanClient.startForWsUrl(url)
    }

    private fun startLanDiscovery() {
        val prefs = getSharedPreferences("carrot_hud_prefs", MODE_PRIVATE)
        val lastLan = prefs.getString("last_lan_ws_url", null)?.substringBefore(":")?.trim()
        val lastTs = prefs.getString("last_tailscale_ws_url", "100.96.185.76")?.substringBefore(":")?.trim()
        val priorityIps = listOfNotNull(lastLan, "192.168.43.1", "172.30.1.62").distinct()
        discoveryListener.start(
            priorityLanIps = priorityIps,
            fallbackTailscaleIp = lastTs,
        ) { foundIp, _ ->
            val st = wsClient.state.value
            val target = "$foundIp:7000"
            val alreadyOnTarget = st.hostLabel == target
            // Connect immediately if auto mode is on, not connected/demo, and either new target or currently disconnected
            if (autoLanMode && st.status != WsStatus.CONNECTED && st.status != WsStatus.DEMO &&
                (!alreadyOnTarget || st.status == WsStatus.DISCONNECTED)
            ) {
                connectAll(target)
            }
        }
    }

    private fun registerNetworkChangeCallback() {
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val st = wsClient.state.value
                    if (st.status != WsStatus.CONNECTED && st.status != WsStatus.DEMO) {
                        wsClient.reconnectNow()
                        if (autoLanMode) {
                            discoveryListener.stop()
                            startLanDiscovery()
                        }
                    }
                }
            }
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb)
            networkCallback = cb
        }
    }

    private fun unregisterNetworkChangeCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        }
    }

    private fun extractHostPort(url: String): String? = try {
        val uri = URI(url)
        val h = uri.host ?: return null
        val p = if (uri.port > 0) uri.port else 7000
        "$h:$p"
    } catch (_: Exception) {
        null
    }

    /**
     * In multi-window / Samsung App-Pair split-screen, fit strictly within system windows so the
     * bottom dashboard dock is NEVER clipped off by system bars or nMirror2/DHU framing!
     * In dedicated fullscreen, use edge-to-edge immersive mode.
     */
    private fun updateSystemBarsForWindowMode() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (isInMultiWindowMode) {
            WindowCompat.setDecorFitsSystemWindows(window, true)
            controller.show(WindowInsetsCompat.Type.systemBars())
        } else {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}

@Composable
private fun CarrotHudMainScreen(
    wsClient: HudWebSocketClient,
    interpolator: TelemetryInterpolator,
    fusedFrameFlow: MutableStateFlow<HudTelemetryFrame>,
    labelsFlow: MutableStateFlow<List<ProjectedObjectLabel>>,
    discoveredIpFlow: kotlinx.coroutines.flow.StateFlow<String?>,
    scanStatusFlow: kotlinx.coroutines.flow.StateFlow<String>,
    appUpdater: AppUpdater,
    initialAutoLanMode: Boolean,
    onAutoLanModeChanged: (Boolean) -> Unit,
    onRescanLan: () -> Unit,
    initialUiScale: Float,
    onSaveUiScale: (Float) -> Unit,
    initialBottomMarginDp: Int,
    onSaveBottomMarginDp: (Int) -> Unit,
    initialNotifFallback: Boolean,
    onNotifFallbackChanged: (Boolean) -> Unit,
    initialUpdateUrl: String,
    onSaveUpdateUrl: (String) -> Unit,
    onConnectRequest: (url: String, manualLock: Boolean) -> Unit,
    onStopSidecars: () -> Unit,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val conn by wsClient.state.collectAsState()
    val frame by fusedFrameFlow.collectAsState()
    val labels by labelsFlow.collectAsState()
    val discoveredIp by discoveredIpFlow.collectAsState()
    val scanStatus by scanStatusFlow.collectAsState()
    val updateState by appUpdater.state.collectAsState()

    var cameraPreset by remember { mutableStateOf(CameraPreset.STANDARD_FSD) }
    var showSettings by remember { mutableStateOf(false) }
    var autoLanMode by remember { mutableStateOf(initialAutoLanMode) }
    var urlInput by remember(conn.hostLabel) { mutableStateOf(conn.hostLabel.ifBlank { conn.url }) }
    var uiScaleMul by remember { mutableFloatStateOf(initialUiScale) }
    var bottomMarginDp by remember { mutableIntStateOf(initialBottomMarginDp) }
    var notifFallback by remember { mutableStateOf(initialNotifFallback) }
    var updateUrlInput by remember { mutableStateOf(initialUpdateUrl) }
    var glViewRef by remember { mutableStateOf<BirdEyeGlSurfaceView?>(null) }

    DisposableEffect(cameraPreset) {
        glViewRef?.birdEyeRenderer?.cameraPreset = cameraPreset
        onDispose {}
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(HudColors.AsphaltBg)
            .safeDrawingPadding()
            .padding(bottom = bottomMarginDp.dp)
    ) {
        val metrics = remember(maxWidth, maxHeight, uiScaleMul) {
            HudLayoutMetrics.fromConstraints(maxWidth, maxHeight, userScaleMultiplier = uiScaleMul)
        }
        val isCompact = metrics.mode == HudLayoutMode.COMPACT
        val wPx = constraints.maxWidth.toFloat()
        val hPx = constraints.maxHeight.toFloat()

        // 1. Full-screen 60fps OpenGL ES 3.0 3D Bird's-Eye View (auto-adapts FOV to split-screen ratio!)
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { c ->
                BirdEyeGlSurfaceView(c, interpolator) { projected ->
                    labelsFlow.value = projected
                }.also { glViewRef = it }
            },
        )

        // 2. 3D-Projected current-lane lead callouts ONLY (앞차 & 앞의 앞차 when detected)
        for (lbl in labels) {
            val px = (lbl.normX * wPx).roundToInt()
            val py = (lbl.normY * hPx).roundToInt()
            val offsetX = if (lbl.role == "lead2") px - (if (isCompact) 95 else 140) else px + 10
            LeadVehicleCallout(
                label = lbl,
                compact = isCompact,
                modifier = Modifier
                    .offset { IntOffset(offsetX, py - 24) }
                    .alpha(lbl.alpha)
            )
        }

        // 3. Left/Right Blindspot Edge Warning Glow + Vector Alert Pill
        BlindspotEdgeOverlay(
            leftActive = frame.ego.leftBlindspot,
            rightActive = frame.ego.rightBlindspot,
            modifier = Modifier.fillMaxSize(),
        )

        // 4. Adaptive Top Status Bar (never overlaps in narrow split-screen!)
        StatusBarOverlay(
            conn = conn,
            frame = frame,
            metrics = metrics,
            onSettingsClick = if (isCompact) ({ showSettings = true }) else null,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        // 5. Adaptive TBT + Recommended Lanes + Camera Card
        TbtCardOverlay(
            frame = frame,
            metrics = metrics,
            modifier = Modifier
                .align(if (isCompact) Alignment.TopCenter else Alignment.TopStart)
                .padding(
                    top = metrics.statusBarHeight + if (isCompact) metrics.dp(5f) else metrics.dp(10f),
                    start = if (isCompact) 0.dp else metrics.edgePad,
                ),
        )

        if (isCompact) {
            // COMPACT Split-Screen Bottom Layout: cleanly inside safeDrawingPadding()!
            if (frame.ego.lanePos.active) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = metrics.speedDialSize + metrics.edgePad + metrics.dp(10f)),
                ) {
                    CanLanePositionMicroBar(
                        lanePos = frame.ego.lanePos,
                        leftLaneCode = frame.ego.leftLaneLine,
                        rightLaneCode = frame.ego.rightLaneLine,
                        blinkerActive = frame.ego.leftBlinker || frame.ego.rightBlinker,
                    )
                }
            }
            CompactBottomDashboardDock(
                frame = frame,
                metrics = metrics,
                isHighBirdEye = cameraPreset == CameraPreset.HIGH_BIRDEYE,
                onToggleCamera = {
                    cameraPreset = if (cameraPreset == CameraPreset.STANDARD_FSD) {
                        CameraPreset.HIGH_BIRDEYE
                    } else {
                        CameraPreset.STANDARD_FSD
                    }
                },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        } else {
            // MEDIUM / WIDE Layout:
            SettingsFab(
                onClick = { showSettings = true },
                sizeDp = metrics.fabSize,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = metrics.statusBarHeight + metrics.dp(10f), end = metrics.edgePad),
            )
            if (updateState.phase == com.carrothud.app.update.UpdatePhase.UPDATE_AVAILABLE) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = metrics.statusBarHeight + metrics.dp(8f), end = metrics.edgePad - 1.dp)
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(HudColors.GreenEngaged)
                        .border(1.5.dp, Color(0xFF0E131B), CircleShape)
                )
            }

            if (metrics.showVerticalAccel) {
                VerticalAccelGauge(
                    aEgoMs2 = frame.ego.aEgoMs2,
                    gapLevel = frame.ego.gapLevel,
                    metrics = metrics,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = metrics.statusBarHeight + metrics.fabSize + metrics.dp(18f), end = metrics.edgePad + 4.dp),
                )
            }

            CameraViewFab(
                isHighBirdEye = cameraPreset == CameraPreset.HIGH_BIRDEYE,
                sizeDp = metrics.fabSize,
                onClick = {
                    cameraPreset = if (cameraPreset == CameraPreset.STANDARD_FSD) {
                        CameraPreset.HIGH_BIRDEYE
                    } else {
                        CameraPreset.STANDARD_FSD
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = metrics.edgePad, bottom = metrics.edgePad),
            )

            val badgeLabel = when {
                frame.control.enabled -> frame.noa.badgeText.ifBlank { "CARROT NOA" }
                frame.control.latActive -> "CARROT LAT"
                else -> "STANDBY"
            }
            val pillBg = when {
                frame.control.enabled -> Color(0xE81682E8)
                frame.control.latActive -> Color(0xE01A6EC4)
                else -> Color(0xCC252C38)
            }
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = metrics.edgePad),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(metrics.dp(6f)),
            ) {
                if (frame.ego.lanePos.active) {
                    CanLanePositionMicroBar(
                        lanePos = frame.ego.lanePos,
                        leftLaneCode = frame.ego.leftLaneLine,
                        rightLaneCode = frame.ego.rightLaneLine,
                        blinkerActive = frame.ego.leftBlinker || frame.ego.rightBlinker,
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(metrics.dp(13f)))
                        .background(pillBg)
                        .border(1.dp, if (frame.control.latActive || frame.control.enabled) HudColors.CyanGlow.copy(alpha = 0.7f) else HudColors.GlassBorder, RoundedCornerShape(metrics.dp(13f)))
                        .padding(horizontal = metrics.dp(14f), vertical = metrics.dp(5f)),
                ) {
                    Text(
                        text = badgeLabel,
                        color = Color.White,
                        fontSize = metrics.sp(11.5f),
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.5.sp,
                    )
                }
            }

            SpeedClusterOverlay(
                frame = frame,
                metrics = metrics,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = metrics.edgePad, bottom = (metrics.edgePad - 4.dp).coerceAtLeast(4.dp)),
            )
        }
    }

    if (showSettings) {
        HudSettingsDialog(
            conn = conn,
            discoveredIp = discoveredIp,
            scanStatus = scanStatus,
            autoLanMode = autoLanMode,
            onToggleAutoLanMode = {
                autoLanMode = it
                onAutoLanModeChanged(it)
            },
            onRescanLan = onRescanLan,
            urlInput = urlInput,
            onUrlChange = { urlInput = it },
            cameraPreset = cameraPreset,
            onCameraPresetChange = { cameraPreset = it },
            uiScaleMultiplier = uiScaleMul,
            onUiScaleChange = {
                uiScaleMul = it
                onSaveUiScale(it)
            },
            bottomSafeMarginDp = bottomMarginDp,
            onBottomSafeMarginChange = {
                bottomMarginDp = it
                onSaveBottomMarginDp(it)
            },
            enableNotifFallback = notifFallback,
            onToggleNotifFallback = {
                notifFallback = it
                onNotifFallbackChanged(it)
            },
            updateUrlInput = updateUrlInput,
            onUpdateUrlChange = {
                updateUrlInput = it
                onSaveUpdateUrl(it)
            },
            updateState = updateState,
            onCheckUpdate = { url ->
                onSaveUpdateUrl(url)
                appUpdater.checkForUpdate(url, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME)
            },
            onInstallUpdate = { apkUrl ->
                appUpdater.downloadAndInstall(ctx, apkUrl)
            },
            onConnect = { url, manualLock ->
                if (manualLock) autoLanMode = false
                onConnectRequest(url, manualLock)
            },
            onStartDemo = {
                onStopSidecars()
                wsClient.startBuiltInDemo()
            },
            onSelectScenario = { wsClient.sendScenario(it) },
            onDismiss = { showSettings = false },
        )
    }
}

@Composable
private fun LeadVehicleCallout(label: ProjectedObjectLabel, compact: Boolean = false, modifier: Modifier = Modifier) {
    val isLead1 = label.role == "lead1"
    val accent = if (isLead1) HudColors.OrangeLead else HudColors.CyanGlow
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(if (compact) 8.dp else 10.dp))
            .background(Color(0xDD101620))
            .border(1.dp, accent.copy(alpha = 0.7f), RoundedCornerShape(if (compact) 8.dp else 10.dp))
            .padding(horizontal = if (compact) 7.dp else 10.dp, vertical = if (compact) 3.dp else 5.dp),
    ) {
        Text(
            text = if (isLead1) "● 앞차" else "● 앞의 앞차",
            color = accent,
            fontSize = if (compact) 9.5.sp else 11.sp,
            fontWeight = FontWeight.ExtraBold,
        )
        Text(
            text = "${"%.1f".format(label.dRel)}m · ${label.vAbsKph.roundToInt()}km/h",
            color = HudColors.TextPrimary,
            fontSize = if (compact) 10.5.sp else 12.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun CanLanePositionMicroBar(
    lanePos: CanLanePositionState,
    leftLaneCode: Int,
    rightLaneCode: Int,
    blinkerActive: Boolean,
) {
    val halfW = (lanePos.laneWidthM * 0.5f).coerceIn(1.2f, 2.3f)
    val normOffset = (lanePos.lateralOffsetM / halfW).coerceIn(-0.92f, 0.92f)
    val closeEdge = !blinkerActive && (
        (lanePos.leftValid && lanePos.leftDistM < 0.85f) ||
        (lanePos.rightValid && lanePos.rightDistM < 0.85f)
    )
    val dotColor = if (closeEdge) HudColors.AmberWarn else HudColors.CyanGlow
    fun edgeColor(code: Int, valid: Boolean): Color = when {
        !valid -> Color(0x4464748B)
        code / 10 == 2 -> Color(0xFFFACC15)
        code / 10 == 3 -> Color(0xFF3B82F6)
        else -> Color(0xFFE2E8F0)
    }

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xC8101622))
            .border(1.dp, if (closeEdge) HudColors.AmberWarn.copy(alpha = 0.7f) else Color(0x553B4D66), RoundedCornerShape(10.dp))
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Text(
            text = if (lanePos.leftValid) "${"%.1f".format(lanePos.leftDistM)}m" else "--",
            color = if (lanePos.leftValid) HudColors.TextPrimary else HudColors.TextMuted,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(2.5.dp)
                    .height(12.dp)
                    .clip(RoundedCornerShape(1.dp))
                    .background(edgeColor(leftLaneCode, lanePos.leftValid))
            )
            Box(
                modifier = Modifier
                    .width(58.dp)
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(Color(0x881E293B)),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(8.dp)
                        .background(Color(0x4494A3B8))
                )
                Box(
                    modifier = Modifier
                        .offset(x = (normOffset * 22f).dp)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
            }
            Box(
                modifier = Modifier
                    .width(2.5.dp)
                    .height(12.dp)
                    .clip(RoundedCornerShape(1.dp))
                    .background(edgeColor(rightLaneCode, lanePos.rightValid))
            )
        }
        Text(
            text = if (lanePos.rightValid) "${"%.1f".format(lanePos.rightDistM)}m" else "--",
            color = if (lanePos.rightValid) HudColors.TextPrimary else HudColors.TextMuted,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
        )
        if (lanePos.source == "can_1b5") {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color(0x4422D3EE))
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            ) {
                Text(
                    text = "CAN",
                    color = HudColors.CyanGlow,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                )
            }
        }
    }
}
