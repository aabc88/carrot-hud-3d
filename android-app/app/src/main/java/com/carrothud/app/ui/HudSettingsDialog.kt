package com.carrothud.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carrothud.app.BuildConfig
import com.carrothud.app.data.ws.HudConnectionState
import com.carrothud.app.data.ws.WsStatus
import com.carrothud.app.gl.CameraPreset
import com.carrothud.app.navi.NaverNaviRepository
import com.carrothud.app.update.AppUpdateState
import com.carrothud.app.update.AppUpdater
import com.carrothud.app.update.UpdatePhase
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HudSettingsDialog(
    conn: HudConnectionState,
    discoveredIp: String?,
    scanStatus: String = "",
    autoLanMode: Boolean,
    onToggleAutoLanMode: (Boolean) -> Unit,
    onRescanLan: () -> Unit,
    urlInput: String,
    onUrlChange: (String) -> Unit,
    cameraPreset: CameraPreset,
    onCameraPresetChange: (CameraPreset) -> Unit,
    uiScaleMultiplier: Float,
    onUiScaleChange: (Float) -> Unit,
    bottomSafeMarginDp: Int,
    onBottomSafeMarginChange: (Int) -> Unit,
    enableNotifFallback: Boolean,
    onToggleNotifFallback: (Boolean) -> Unit,
    updateUrlInput: String,
    onUpdateUrlChange: (String) -> Unit,
    updateState: AppUpdateState,
    onCheckUpdate: (String) -> Unit,
    onInstallUpdate: (String) -> Unit,
    onConnect: (url: String, manualLock: Boolean) -> Unit,
    onStartDemo: () -> Unit,
    onSelectScenario: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val notifAccessGranted = NaverNaviRepository.isNotificationAccessEnabled(ctx)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF151B24),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "CarrotHUD 3D 설정",
                    color = HudColors.TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "v${BuildConfig.VERSION_NAME}",
                    color = HudColors.CyanGlow,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // ── 1. Connection & Auto Hotspot/Wi-Fi Lock ──
                Text("1. CarrotPilot (k8) 연결 · 핫스팟/Wi-Fi 고정", color = HudColors.CyanGlow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                val statusLabel = when (conn.status) {
                    WsStatus.CONNECTED -> "연결됨 · ${conn.hostLabel} (${conn.rxHz.roundToInt()}Hz)"
                    WsStatus.CONNECTING -> "연결 시도 중 · ${conn.hostLabel}"
                    WsStatus.DEMO -> "3D 내장 데모 실행 중"
                    WsStatus.DISCONNECTED -> "연결 대기 중${conn.lastError?.let { " ($it)" } ?: ""}"
                }
                val statusColor = when (conn.status) {
                    WsStatus.CONNECTED -> HudColors.GreenEngaged
                    WsStatus.CONNECTING -> HudColors.AmberWarn
                    WsStatus.DEMO -> HudColors.CyanGlow
                    WsStatus.DISCONNECTED -> HudColors.RedError
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF1B2432))
                        .border(1.dp, statusColor.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(text = statusLabel, color = statusColor, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        if (conn.status != WsStatus.CONNECTED && conn.status != WsStatus.DEMO && scanStatus.isNotBlank()) {
                            Text(text = scanStatus, color = HudColors.TextSecondary, fontSize = 10.sp)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("핫스팟 / Wi-Fi 자동 탐색 (권장)", color = HudColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "TMAP/당근앱과 포트 충돌 없이 로컬 대역을 직접 스캔해 자동 연결하며, 로컬 미발견 시에만 Tailscale로 폴백합니다.",
                            color = HudColors.TextSecondary,
                            fontSize = 10.sp,
                            lineHeight = 13.sp,
                        )
                    }
                    Switch(checked = autoLanMode, onCheckedChange = onToggleAutoLanMode)
                }

                OutlinedTextField(
                    value = urlInput,
                    onValueChange = onUrlChange,
                    label = { Text("IP:7000 또는 WebSocket URL", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!discoveredIp.isNullOrBlank()) {
                        SelectableChip(
                            text = "발견된 Comma: $discoveredIp:7000",
                            selected = true,
                            onClick = {
                                val u = "$discoveredIp:7000"
                                onUrlChange(u)
                                onConnect(u, false)
                                onDismiss()
                            },
                        )
                    }
                    SmallChip("LAN/핫스팟 재탐색") {
                        onToggleAutoLanMode(true)
                        onRescanLan()
                    }
                    SmallChip("Comma (핫스팟)") {
                        onUrlChange("192.168.43.1:7000")
                        onConnect("192.168.43.1:7000", false)
                        onDismiss()
                    }
                    SmallChip("Comma (Tailscale 고정)") {
                        onUrlChange("100.96.185.76:7000")
                        onConnect("100.96.185.76:7000", true)
                        onDismiss()
                    }
                    SmallChip("PC USB (127.0.0.1)") {
                        onUrlChange("127.0.0.1:7000")
                        onConnect("127.0.0.1:7000", true)
                        onDismiss()
                    }
                }

                if (conn.status == WsStatus.CONNECTED && !conn.url.contains("/ws/compact_state")) {
                    Text("Mock 시나리오 전환", color = HudColors.TextSecondary, fontSize = 11.sp)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (s in listOf("auto", "highway", "overtake", "exit_ramp", "city")) {
                            SmallChip(s) { onSelectScenario(s) }
                        }
                    }
                }

                // ── 2. Responsive Display Scale, Split-Screen Safe Margin & Camera ──
                Text("2. 화면 크기 · 분할화면 여백 · 3D 시점", color = HudColors.CyanGlow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text("글씨 · UI 크기 배율 (${(uiScaleMultiplier * 100).roundToInt()}%)", color = HudColors.TextSecondary, fontSize = 11.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (preset in listOf(0.80f, 0.90f, 1.00f, 1.15f, 1.30f)) {
                        SelectableChip(
                            text = "${(preset * 100).roundToInt()}%",
                            selected = kotlin.math.abs(uiScaleMultiplier - preset) < 0.03f,
                            onClick = { onUiScaleChange(preset) },
                        )
                    }
                }
                Text("하단 안전 여백 (분할화면/미러링 잘림 방지: ${bottomSafeMarginDp}dp)", color = HudColors.TextSecondary, fontSize = 11.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (margin in listOf(0, 12, 24, 40)) {
                        SelectableChip(
                            text = "${margin}dp",
                            selected = bottomSafeMarginDp == margin,
                            onClick = { onBottomSafeMarginChange(margin) },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectableChip(
                        text = "FSD 표준 뷰",
                        selected = cameraPreset == CameraPreset.STANDARD_FSD,
                        onClick = { onCameraPresetChange(CameraPreset.STANDARD_FSD) },
                    )
                    SelectableChip(
                        text = "상공 버드뷰",
                        selected = cameraPreset == CameraPreset.HIGH_BIRDEYE,
                        onClick = { onCameraPresetChange(CameraPreset.HIGH_BIRDEYE) },
                    )
                }

                // ── 3. Navigation Source ──
                Text("3. 내비게이션 연동 (외부모니터 우선)", color = HudColors.CyanGlow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("네이버내비 알림 폴백 사용", color = HudColors.TextPrimary, fontSize = 12.sp)
                    Switch(checked = enableNotifFallback, onCheckedChange = onToggleNotifFallback)
                }
                if (enableNotifFallback) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SmallChip(if (notifAccessGranted) "알림 권한 허용됨 ✓" else "알림 접근 권한 설정") {
                            NaverNaviRepository.openNotificationAccessSettings(ctx)
                        }
                        SmallChip("테스트 TBT 주입") {
                            NaverNaviRepository.injectSimulatedNotification(
                                title = "320m 앞 판교IC 오른쪽 고속도로 출구",
                                body = "과속단속 80km/h 250m 앞 · 14.2km 남음 15분",
                            )
                            onDismiss()
                        }
                        SmallChip("초기화") { NaverNaviRepository.clear() }
                    }
                }

                // ── 4. In-App OTA Update Section ──
                Text("4. 앱 자동 업데이트 (현재 v${BuildConfig.VERSION_NAME} · #${BuildConfig.VERSION_CODE})", color = HudColors.CyanGlow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text(
                    text = "공식 24시간 GitHub OTA 서버에서 최신 버전을 확인하고 앱 안에서 바로 다운로드·설치합니다.",
                    color = HudColors.TextSecondary,
                    fontSize = 10.5.sp,
                    lineHeight = 14.sp,
                )
                OutlinedTextField(
                    value = updateUrlInput,
                    onValueChange = onUpdateUrlChange,
                    label = { Text("OTA 주소 (latest.json / GitHub / .apk)", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SelectableChip(
                        text = if (updateState.phase == UpdatePhase.CHECKING) "확인 중..." else "업데이트 확인",
                        selected = true,
                        onClick = { onCheckUpdate(updateUrlInput.trim()) },
                    )
                    val canInstall = updateState.phase == UpdatePhase.UPDATE_AVAILABLE ||
                        updateState.phase == UpdatePhase.READY_TO_INSTALL ||
                        (updateState.phase == UpdatePhase.UP_TO_DATE && updateState.apkUrl.isNotBlank())
                    if (canInstall) {
                        val btnText = when (updateState.phase) {
                            UpdatePhase.READY_TO_INSTALL -> "지금 설치"
                            UpdatePhase.UP_TO_DATE -> "강제 재설치"
                            else -> "다운로드 및 설치"
                        }
                        SelectableChip(
                            text = btnText,
                            selected = true,
                            onClick = { onInstallUpdate(updateState.apkUrl) },
                        )
                    }
                    SmallChip("기본 공식 OTA 주소") {
                        onUpdateUrlChange(AppUpdater.DEFAULT_OTA_MANIFEST_URL)
                        onCheckUpdate(AppUpdater.DEFAULT_OTA_MANIFEST_URL)
                    }
                    SmallChip("APK 다운주소 복사") {
                        val copyUrl = updateState.apkUrl.ifBlank { AppUpdater.PERMANENT_LATEST_APK_URL }
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("CarrotHUD APK", copyUrl))
                        Toast.makeText(ctx, "APK 다운로드 주소 복사됨", Toast.LENGTH_SHORT).show()
                    }
                    SmallChip("브라우저로 다운") {
                        val dlUrl = updateState.apkUrl.ifBlank { AppUpdater.PERMANENT_LATEST_APK_URL }
                        runCatching {
                            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(dlUrl)))
                        }
                    }
                }
                if (updateState.statusText.isNotBlank()) {
                    val col = when (updateState.phase) {
                        UpdatePhase.UPDATE_AVAILABLE, UpdatePhase.READY_TO_INSTALL -> HudColors.GreenEngaged
                        UpdatePhase.ERROR -> HudColors.RedError
                        else -> HudColors.TextSecondary
                    }
                    Text(text = updateState.statusText, color = col, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                }
                if (updateState.phase == UpdatePhase.DOWNLOADING) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(Color(0xFF232C3B))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(updateState.progress.coerceIn(0.02f, 1f))
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(3.dp))
                                .background(HudColors.CyanActive)
                        )
                    }
                }
                if (updateState.releaseNotes.isNotBlank()) {
                    Text(
                        text = "변경사항: ${updateState.releaseNotes}",
                        color = HudColors.TextSecondary,
                        fontSize = 10.5.sp,
                        lineHeight = 14.sp,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val trimmed = urlInput.trim()
                val isTailscale = trimmed.contains("100.")
                onConnect(trimmed, isTailscale)
                onDismiss()
            }) { Text("서버 연결", color = HudColors.CyanActive, fontWeight = FontWeight.Bold) }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    onStartDemo()
                    onDismiss()
                }) { Text("내장 데모", color = HudColors.GreenEngaged) }
                TextButton(onClick = onDismiss) { Text("닫기", color = HudColors.TextMuted) }
            }
        },
    )
}

@Composable
private fun SmallChip(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF232C3B))
            .border(1.dp, Color(0xFF39475E), RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
    ) {
        Text(text = text, color = Color(0xFFDCE6F5), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun SelectableChip(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Color(0x382CA8FF) else Color(0xFF232C3B))
            .border(1.dp, if (selected) HudColors.CyanActive else Color(0xFF39475E), RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp),
    ) {
        Text(
            text = text,
            color = if (selected) HudColors.CyanGlow else Color(0xFFDCE6F5),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}
