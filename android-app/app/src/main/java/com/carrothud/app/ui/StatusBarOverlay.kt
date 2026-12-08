package com.carrothud.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carrothud.app.data.model.HudTelemetryFrame
import com.carrothud.app.data.ws.HudConnectionState
import com.carrothud.app.data.ws.WsStatus
import kotlin.math.roundToInt

/**
 * Adaptive top status bar that cleanly prevents text overlap across:
 *  - WIDE:    Left navi+road | Center `carrotpilot ●` | Right full link status + signal/WiFi
 *  - MEDIUM:  Left navi+road (ellipsized) | Optional center logo | Right compact Hz + signal
 *  - COMPACT: Left road name (ellipsized) | Right compact Hz + dot + inline Settings trigger
 */
@Composable
fun StatusBarOverlay(
    conn: HudConnectionState,
    frame: HudTelemetryFrame,
    metrics: HudLayoutMetrics,
    onSettingsClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val cleanRoad = frame.navi.roadName.trim().takeIf { it.isNotEmpty() && !it.startsWith("route=", true) } ?: ""
    val roadSuffix = if (cleanRoad.isNotEmpty()) " · $cleanRoad" else ""
    val isCompact = metrics.mode == HudLayoutMode.COMPACT

    val naviLabel = when {
        frame.navi.offRoute -> if (isCompact) "경로 이탈" else "경로 이탈 · 재탐색 중"
        isCompact && cleanRoad.isNotEmpty() -> cleanRoad
        frame.navi.active && frame.navi.source == "carrot_navi" -> if (isCompact) "외부내비" else "외부모니터 내비$roadSuffix"
        frame.navi.active && frame.navi.source in listOf("naver", "fused") -> if (isCompact) "네이버내비" else "네이버내비$roadSuffix"
        frame.navi.active && frame.navi.source == "carrotman" -> if (isCompact) "당근 내비" else "순정 · 당근 내비$roadSuffix"
        else -> if (isCompact) "안내 대기" else "내비 안내 대기"
    }
    val naviDotColor = when {
        frame.navi.offRoute -> HudColors.AmberWarn
        frame.navi.active -> HudColors.GreenEngaged
        else -> HudColors.TextMuted
    }

    val centerDotColor = when {
        conn.status == WsStatus.DISCONNECTED -> HudColors.RedError
        conn.status == WsStatus.CONNECTING -> HudColors.AmberWarn
        frame.control.enabled -> HudColors.GreenEngaged
        frame.control.latActive -> HudColors.CyanActive
        else -> HudColors.TextMuted
    }

    val rightStatusText = when (conn.status) {
        WsStatus.CONNECTED -> {
            if (isCompact) {
                "${conn.rxHz.roundToInt()}Hz"
            } else if (metrics.mode == HudLayoutMode.MEDIUM) {
                "연결됨 · ${conn.rxHz.roundToInt()}Hz"
            } else {
                val rttPart = if (conn.rttMs >= 0) " · ${conn.rttMs}ms" else ""
                "carrotpilot 연결됨$rttPart · ${conn.rxHz.roundToInt()}Hz"
            }
        }
        WsStatus.DEMO -> if (isCompact) "DEMO" else "3D 데모 · 60fps"
        WsStatus.CONNECTING -> if (isCompact) "연결 중" else "carrotpilot 연결 중..."
        WsStatus.DISCONNECTED -> "끊김"
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(metrics.statusBarHeight)
            .background(Color(0xD40C1017)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(metrics.statusBarHeight)
                .padding(horizontal = metrics.edgePad),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Left: Navigation source + road name (shrinks smoothly with ellipsis!)
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(metrics.dp(6f)),
            ) {
                Box(
                    modifier = Modifier
                        .size(metrics.dp(7.5f).coerceAtLeast(6.dp))
                        .clip(CircleShape)
                        .background(naviDotColor)
                )
                Text(
                    text = naviLabel,
                    color = HudColors.TextPrimary.copy(alpha = 0.90f),
                    fontSize = metrics.sp(if (isCompact) 12.5f else 12.5f),
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Center: carrotpilot logo (ONLY when screen has plenty of horizontal room!)
            if (metrics.showCenterLogo) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text(
                        text = "carrotpilot",
                        color = HudColors.TextPrimary,
                        fontSize = metrics.sp(17f),
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.3.sp,
                        maxLines = 1,
                    )
                    Box(contentAlignment = Alignment.Center) {
                        Box(
                            modifier = Modifier
                                .size(14.dp)
                                .clip(CircleShape)
                                .background(centerDotColor.copy(alpha = 0.28f))
                        )
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(centerDotColor)
                        )
                    }
                    if (frame.noa.active && frame.noa.badgeText.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0x382CA8FF))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = frame.noa.badgeText,
                                color = HudColors.CyanGlow,
                                fontSize = metrics.sp(10f),
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            // Right: Connection telemetry + signal icon (+ inline compact settings icon in COMPACT mode)
            Row(
                modifier = if (metrics.showCenterLogo) Modifier.weight(1f) else Modifier,
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isCompact) {
                    Box(
                        modifier = Modifier
                            .size(metrics.dp(7f).coerceAtLeast(6.dp))
                            .clip(CircleShape)
                            .background(centerDotColor)
                    )
                    Spacer(Modifier.width(metrics.dp(5f)))
                }
                Text(
                    text = rightStatusText,
                    color = HudColors.TextSecondary,
                    fontSize = metrics.sp(if (isCompact) 11.5f else 11.5f),
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(metrics.dp(if (isCompact) 6f else 8f)))
                SignalAndWifiIcon(
                    connected = conn.status == WsStatus.CONNECTED || conn.status == WsStatus.DEMO,
                    barColor = if (conn.status == WsStatus.CONNECTED) HudColors.GreenEngaged else HudColors.CyanActive,
                    compact = isCompact,
                    scale = metrics.scale,
                )
                if (isCompact && onSettingsClick != null) {
                    Spacer(Modifier.width(metrics.dp(8f)))
                    val btnSz = metrics.dp(24f).coerceAtLeast(22.dp)
                    Box(
                        modifier = Modifier
                            .size(btnSz)
                            .clip(CircleShape)
                            .background(Color(0xCC1C2636))
                            .clickable(onClick = onSettingsClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        Canvas(modifier = Modifier.size(btnSz * 0.56f)) {
                            val w = size.width
                            val h = size.height
                            val lineCol = Color(0xFFD0DCEB)
                            for ((yf, xf) in listOf(0.22f to 0.35f, 0.50f to 0.72f, 0.78f to 0.42f)) {
                                val y = h * yf
                                drawLine(lineCol, Offset(0f, y), Offset(w, y), strokeWidth = (h * 0.11f), cap = StrokeCap.Round)
                                drawCircle(HudColors.CyanActive, radius = (h * 0.14f), center = Offset(w * xf, y))
                            }
                        }
                    }
                }
            }
        }

        // Subtle bottom hairline
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(1.dp)
                .background(Color(0x55303E52))
        )
    }
}

@Composable
private fun SignalAndWifiIcon(connected: Boolean, barColor: Color, compact: Boolean = false, scale: Float = 1f) {
    val s = scale.coerceAtLeast(0.8f)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(modifier = Modifier.size(width = (15f * s).dp, height = (12f * s).dp)) {
            val activeCol = if (connected) barColor else HudColors.TextMuted
            val heights = floatArrayOf(0.42f, 0.70f, 1.0f)
            val bw = size.width / 4.5f
            for (i in 0..2) {
                val h = size.height * heights[i]
                drawRoundRect(
                    color = activeCol,
                    topLeft = Offset(i * (bw + size.width * 0.11f), size.height - h),
                    size = Size(bw, h),
                    cornerRadius = CornerRadius(1.5f, 1.5f),
                )
            }
        }
        if (!compact) {
            Spacer(Modifier.width((6f * s).dp))
            Canvas(modifier = Modifier.size((15f * s).dp)) {
                val col = if (connected) HudColors.TextPrimary.copy(alpha = 0.85f) else HudColors.TextMuted
                val cx = size.width * 0.5f
                val cy = size.height * 0.78f
                val stroke = Stroke(width = size.width * 0.10f, cap = StrokeCap.Round)
                drawArc(col, 225f, 90f, false, Offset(cx - size.width * 0.44f, cy - size.width * 0.44f), Size(size.width * 0.88f, size.width * 0.88f), style = stroke)
                drawArc(col, 225f, 90f, false, Offset(cx - size.width * 0.26f, cy - size.width * 0.26f), Size(size.width * 0.52f, size.width * 0.52f), style = stroke)
                drawCircle(col, radius = size.width * 0.10f, center = Offset(cx, cy))
            }
        }
    }
}
