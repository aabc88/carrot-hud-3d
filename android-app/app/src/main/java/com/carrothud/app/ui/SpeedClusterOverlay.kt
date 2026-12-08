package com.carrothud.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carrothud.app.data.model.HudTelemetryFrame
import kotlin.math.roundToInt

/**
 * Right-side & Bottom-right driving cluster overlays, scaled smoothly by `HudLayoutMetrics`,
 * plus a unified horizontal `CompactBottomDashboardDock` for narrow split-screen (`COMPACT`).
 */
@Composable
fun SettingsFab(
    onClick: () -> Unit,
    sizeDp: Dp = 42.dp,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(sizeDp)
            .clip(CircleShape)
            .background(Color(0xD8181E2A))
            .border(1.dp, HudColors.GlassBorder, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(sizeDp * 0.48f)) {
            val w = size.width
            val h = size.height
            val lineCol = Color(0xFFD0DCEB)
            val rows = listOf(0.22f to 0.35f, 0.50f to 0.72f, 0.78f to 0.42f)
            for ((yf, xf) in rows) {
                val y = h * yf
                drawLine(lineCol, Offset(0f, y), Offset(w, y), strokeWidth = 1.8.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(HudColors.CyanActive, radius = 2.5.dp.toPx(), center = Offset(w * xf, y))
            }
        }
    }
}

@Composable
fun CameraViewFab(
    isHighBirdEye: Boolean,
    onClick: () -> Unit,
    sizeDp: Dp = 42.dp,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(sizeDp)
            .clip(CircleShape)
            .background(Color(0xD8181E2A))
            .border(
                width = 1.dp,
                color = if (isHighBirdEye) HudColors.CyanActive else HudColors.GlassBorder,
                shape = CircleShape,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(sizeDp * 0.44f)) {
            val p = Path().apply {
                moveTo(size.width * 0.88f, size.height * 0.12f)
                lineTo(size.width * 0.10f, size.height * 0.48f)
                lineTo(size.width * 0.48f, size.height * 0.54f)
                lineTo(size.width * 0.54f, size.height * 0.90f)
                close()
            }
            drawPath(p, color = if (isHighBirdEye) HudColors.CyanGlow else Color(0xFFE0EAF6))
        }
    }
}

@Composable
fun VerticalAccelGauge(
    aEgoMs2: Float,
    gapLevel: Int,
    metrics: HudLayoutMetrics,
    modifier: Modifier = Modifier,
) {
    val barH = (86f * metrics.scale).coerceAtLeast(58f).dp
    val barW = (20f * metrics.scale).coerceAtLeast(16f).dp
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(metrics.dp(4f)),
    ) {
        Text("가속", color = HudColors.TextMuted, fontSize = metrics.sp(10f), fontWeight = FontWeight.Medium)
        Canvas(modifier = Modifier.width(barW).height(barH)) {
            val cx = size.width * 0.5f
            val trackW = size.width * 0.25f
            val midY = size.height * 0.5f

            drawRoundRect(
                color = Color(0xCC2A3444),
                topLeft = Offset(cx - trackW * 0.5f, 0f),
                size = Size(trackW, size.height),
                cornerRadius = CornerRadius(trackW * 0.5f, trackW * 0.5f),
            )

            val norm = (aEgoMs2 / 2.2f).coerceIn(-1f, 1f)
            val knobY = midY - norm * (size.height * 0.44f)
            val fillCol = if (norm >= 0f) HudColors.GreenEngaged else HudColors.OrangeLead
            val topY = minOf(midY, knobY)
            val botY = maxOf(midY, knobY)
            drawRoundRect(
                color = fillCol,
                topLeft = Offset(cx - trackW * 0.5f, topY),
                size = Size(trackW, (botY - topY).coerceAtLeast(2f)),
                cornerRadius = CornerRadius(trackW * 0.5f, trackW * 0.5f),
            )

            drawCircle(Color.White.copy(alpha = 0.28f), radius = size.width * 0.40f, center = Offset(cx, knobY))
            drawCircle(Color(0xFFF4F8FF), radius = size.width * 0.24f, center = Offset(cx, knobY))
        }
        Text("감속", color = HudColors.TextMuted, fontSize = metrics.sp(10f), fontWeight = FontWeight.Medium)
        Text(
            text = "GAP ${gapLevel.coerceIn(1, 4)}",
            color = HudColors.CyanGlow.copy(alpha = 0.85f),
            fontSize = metrics.sp(9f),
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
fun SpeedClusterOverlay(
    frame: HudTelemetryFrame,
    metrics: HudLayoutMetrics,
    modifier: Modifier = Modifier,
) {
    val ego = frame.ego
    val nav = frame.navi
    val vKph = ego.vEgoKph.coerceAtLeast(0f)
    val limitKph = nav.roadLimitKph
    val overspeed = limitKph > 0 && vKph > limitKph + 8f
    val active = frame.control.enabled || frame.control.latActive

    val badgeSz = metrics.badgeCircleSize
    val dialSz = metrics.speedDialSize

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // Top mini badges: Cruise SET circle + Korean Red-Ring Speed Limit Sign
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(end = 4.dp),
        ) {
            CruiseSetBadge(vCruiseKph = ego.vCruiseKph, active = active, sizeDp = badgeSz)
            if (limitKph > 0) {
                KoreanSpeedLimitSign(limitKph = limitKph, sizeDp = badgeSz + 2.dp)
            }
        }

        // Main circular blue-arc speedometer
        BlueArcSpeedDial(vKph = vKph, overspeed = overspeed, dialSize = dialSz)

        if (metrics.showFooterWatermark) {
            Spacer(Modifier.height(1.dp))
            Text(
                text = "naver navigation · carrotpilot",
                color = HudColors.TextMuted.copy(alpha = 0.8f),
                fontSize = metrics.sp(9.5f),
                fontWeight = FontWeight.Normal,
                modifier = Modifier.padding(end = 4.dp),
            )
        }
    }
}

/**
 * Sleek single-row bottom dashboard dock for narrow split-screen (`COMPACT`):
 *   Left:  [Camera] [STANDBY/NOA] [79 SET] [30]
 *   Right: [Compact Blue-Arc 0 km/h Speedometer]
 */
@Composable
fun CompactBottomDashboardDock(
    frame: HudTelemetryFrame,
    metrics: HudLayoutMetrics,
    isHighBirdEye: Boolean,
    onToggleCamera: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ego = frame.ego
    val nav = frame.navi
    val vKph = ego.vEgoKph.coerceAtLeast(0f)
    val limitKph = nav.roadLimitKph
    val overspeed = limitKph > 0 && vKph > limitKph + 8f
    val active = frame.control.enabled || frame.control.latActive

    val badgeLabel = when {
        frame.control.enabled -> frame.noa.badgeText.ifBlank { "NOA" }
        frame.control.latActive -> "LAT"
        else -> "STANDBY"
    }
    val pillBg = when {
        frame.control.enabled -> Color(0xE81682E8)
        frame.control.latActive -> Color(0xE01A6EC4)
        else -> Color(0xCC252C38)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = metrics.edgePad, vertical = metrics.edgePad),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        // Left cluster: Camera toggle + Status pill + SET + Speed Limit (all scaled by metrics.scale!)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(metrics.dp(8f)),
        ) {
            CameraViewFab(
                isHighBirdEye = isHighBirdEye,
                onClick = onToggleCamera,
                sizeDp = metrics.fabSize,
            )
            Column(verticalArrangement = Arrangement.spacedBy(metrics.dp(5f))) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(metrics.dp(6f)),
                ) {
                    CruiseSetBadge(vCruiseKph = ego.vCruiseKph, active = active, sizeDp = metrics.badgeCircleSize)
                    if (limitKph > 0) {
                        KoreanSpeedLimitSign(limitKph = limitKph, sizeDp = metrics.badgeCircleSize)
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(metrics.dp(6f)),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(metrics.dp(10f).coerceIn(8.dp, 18.dp)))
                            .background(pillBg)
                            .border(1.dp, if (active) HudColors.CyanGlow.copy(alpha = 0.7f) else HudColors.GlassBorder, RoundedCornerShape(metrics.dp(10f).coerceIn(8.dp, 18.dp)))
                            .padding(horizontal = metrics.dp(10f), vertical = metrics.dp(4f)),
                    ) {
                        Text(
                            text = badgeLabel,
                            color = Color.White,
                            fontSize = metrics.sp(10.5f),
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 0.4.sp,
                        )
                    }
                    Text(
                        text = "GAP ${ego.gapLevel.coerceIn(1, 4)}",
                        color = HudColors.CyanGlow.copy(alpha = 0.85f),
                        fontSize = metrics.sp(10f),
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        // Right: Compact blue-arc speedometer
        BlueArcSpeedDial(
            vKph = vKph,
            overspeed = overspeed,
            dialSize = metrics.speedDialSize,
        )
    }
}

@Composable
private fun CruiseSetBadge(vCruiseKph: Float, active: Boolean, sizeDp: Dp) {
    val borderW = (sizeDp.value * 0.045f).coerceIn(1.5f, 8f).dp
    val numSp = (sizeDp.value * 0.34f).coerceAtLeast(10f).sp
    val subSp = (sizeDp.value * 0.17f).coerceAtLeast(6.5f).sp
    Box(
        modifier = Modifier
            .size(sizeDp)
            .clip(CircleShape)
            .background(Color(0xE8161E2C))
            .border(borderW, if (active) HudColors.CyanActive else HudColors.TextMuted, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = if (vCruiseKph > 0f) "${vCruiseKph.roundToInt()}" else "--",
                color = if (active) HudColors.CyanGlow else HudColors.TextSecondary,
                fontSize = numSp,
                fontWeight = FontWeight.ExtraBold,
                lineHeight = numSp,
            )
            Text(
                text = "SET",
                color = HudColors.TextSecondary,
                fontSize = subSp,
                fontWeight = FontWeight.Bold,
                lineHeight = subSp,
            )
        }
    }
}

@Composable
private fun KoreanSpeedLimitSign(limitKph: Int, sizeDp: Dp) {
    val borderW = (sizeDp.value * 0.095f).coerceAtLeast(2.6f).dp
    val numSp = (sizeDp.value * if (limitKph >= 100) 0.33f else 0.38f).coerceAtLeast(10f).sp
    Box(
        modifier = Modifier
            .size(sizeDp)
            .clip(CircleShape)
            .background(Color(0xFFF5F7FA))
            .border(borderW, HudColors.RedLimit, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "$limitKph",
            color = Color(0xFF161A22),
            fontSize = numSp,
            fontWeight = FontWeight.Black,
        )
    }
}

@Composable
private fun BlueArcSpeedDial(vKph: Float, overspeed: Boolean, dialSize: Dp) {
    val strokeDp = (dialSize.value * 0.056f).coerceAtLeast(3.5f).dp
    val padDp = (dialSize.value * 0.052f).coerceAtLeast(3f).dp
    val speedSp = (dialSize.value * 0.32f).coerceAtLeast(18f).sp
    val unitSp = (dialSize.value * 0.11f).coerceAtLeast(8f).sp

    Box(
        modifier = Modifier.size(dialSize),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(dialSize)) {
            val pad = padDp.toPx()
            val arcSize = Size(size.width - pad * 2, size.height - pad * 2)
            drawCircle(color = Color(0xEB101620))

            drawArc(
                color = Color(0xDD2A3648),
                startAngle = 135f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = Offset(pad, pad),
                size = arcSize,
                style = Stroke(width = strokeDp.toPx(), cap = StrokeCap.Round),
            )

            val sweep = ((vKph / 150f).coerceIn(0.03f, 1f)) * 270f
            val arcColor = if (overspeed) HudColors.OrangeLead else HudColors.CyanActive
            drawArc(
                color = arcColor,
                startAngle = 135f,
                sweepAngle = sweep,
                useCenter = false,
                topLeft = Offset(pad, pad),
                size = arcSize,
                style = Stroke(width = strokeDp.toPx(), cap = StrokeCap.Round),
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "${vKph.roundToInt()}",
                color = HudColors.TextPrimary,
                fontSize = speedSp,
                fontWeight = FontWeight.ExtraBold,
                lineHeight = speedSp,
            )
            Text(
                text = "km/h",
                color = HudColors.TextSecondary,
                fontSize = unitSp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}
