package com.carrothud.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carrothud.app.data.model.HudTelemetryFrame
import com.carrothud.app.data.model.LaneGuidanceState
import kotlin.math.roundToInt

/**
 * Full-featured Top-Left Frosted Glass Navigation TBT Card:
 *  1. Primary TBT (Turn Arrow + Distance + Korean road/maneuver text)
 *  2. True Korean `추천차로` Lane Strip with per-lane multi-direction vector arrows
 *     (decoded from Naver/TMAP `turn_info` bitmasks: U-turn/Left/SL/Straight/SR/Right)
 *  3. 2nd TBT Next-Turn Preview (`다음 338m · 소래포구역 방면 우회전`)
 *  4. Remaining distance · ETA · Arrival clock (`21:08 도착`) + source pill
 *  5. Speed Camera & Section Speed Camera (with live progress bar!) warning strip
 *  6. Optional Traffic Signal countdown & NOA alert sub-cards
 */
@Composable
fun TbtCardOverlay(
    frame: HudTelemetryFrame,
    metrics: HudLayoutMetrics,
    modifier: Modifier = Modifier,
) {
    if (metrics.mode == HudLayoutMode.COMPACT) {
        CompactTopTbtBanner(frame = frame, metrics = metrics, modifier = modifier)
        return
    }
    val nav = frame.navi
    val cam = nav.camera
    val noa = frame.noa
    val isMed = metrics.mode == HudLayoutMode.MEDIUM

    Column(
        modifier = modifier.width(metrics.tbtCardWidth),
        verticalArrangement = Arrangement.spacedBy(metrics.dp(6f)),
    ) {
        // Main TBT frosted glass card
        val cardRad = metrics.dp(14f)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(cardRad))
                .background(HudColors.GlassCard)
                .border(1.dp, HudColors.GlassBorder, RoundedCornerShape(cardRad))
                .padding(horizontal = metrics.dp(12f), vertical = metrics.dp(9f)),
            verticalArrangement = Arrangement.spacedBy(metrics.dp(6f)),
        ) {
            // Row 1: Primary TBT Arrow + Distance + Maneuver Text
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(metrics.dp(10f)),
            ) {
                TurnArrowIcon(turnType = nav.turnType, modifier = Modifier.size(metrics.dp(38f)))
                Column(modifier = Modifier.weight(1f)) {
                    val primaryDist = when {
                        !nav.active -> "경로 대기"
                        nav.turnType in listOf("straight", "none") && nav.distToTurnM <= 0f -> "직진 주행"
                        else -> formatDistanceKorean(nav.distToTurnM)
                    }
                    val subtitle = nav.tbtText.ifBlank {
                        nav.roadName.ifBlank { "주행 차로 유지" }
                    }
                    Text(
                        text = primaryDist,
                        color = HudColors.TextPrimary,
                        fontSize = metrics.sp(22f),
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                    )
                    Text(
                        text = subtitle,
                        color = HudColors.TextSecondary,
                        fontSize = metrics.sp(11.5f),
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Row 2: Rich Recommended Lanes (`추천차로`) Strip with real per-lane vector direction arrows!
            if (nav.laneGuidance.present && nav.laneGuidance.count in 1..8) {
                RecommendedLanesStrip(
                    lg = nav.laneGuidance,
                    activeTurnType = nav.turnType,
                    metrics = metrics,
                    compact = isMed,
                )
            }

            // Row 3: 2nd TBT Next-Turn Preview (`다음 회전 예고`)
            if (nav.nextTurn.present && (nav.nextTurn.distM > 0f || nav.nextTurn.text.isNotBlank())) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(metrics.dp(7f)))
                        .background(Color(0x991C2534))
                        .padding(horizontal = metrics.dp(8f), vertical = metrics.dp(4.5f)),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(metrics.dp(6f)),
                ) {
                    Text(
                        text = "다음",
                        color = HudColors.CyanGlow,
                        fontSize = metrics.sp(9.5f),
                        fontWeight = FontWeight.ExtraBold,
                    )
                    TurnArrowIcon(turnType = nav.nextTurn.turnType, modifier = Modifier.size(metrics.dp(15f)))
                    val nextDist = if (nav.nextTurn.distM > 0f) formatDistanceKorean(nav.nextTurn.distM) else ""
                    val nextLine = listOf(nextDist, nav.nextTurn.text).filter { it.isNotBlank() }.joinToString(" · ")
                    Text(
                        text = nextLine,
                        color = HudColors.TextPrimary.copy(alpha = 0.88f),
                        fontSize = metrics.sp(10.5f),
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(HudColors.Divider)
            )

            // Row 4: Remaining distance · ETA · Arrival Clock + Source tag
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val remPart = formatRemainDist(nav.remainDistM)
                val etaPart = formatEtaKorean(nav.etaSec)
                val arrPart = formatArrivalClock(nav.etaSec)
                val summary = when {
                    remPart.isNotEmpty() && arrPart.isNotEmpty() -> "$remPart · $etaPart ($arrPart)"
                    remPart.isNotEmpty() -> "남은 거리 $remPart${if (etaPart.isNotEmpty()) " · $etaPart" else ""}"
                    else -> nav.roadName.ifBlank { "실시간 주행 안내" }
                }
                Text(
                    text = summary,
                    color = HudColors.TextSecondary,
                    fontSize = metrics.sp(10.5f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(metrics.dp(5f)))
                val tag = when (nav.source) {
                    "carrot_navi" -> "외부내비"
                    "naver", "fused" -> "NAVER"
                    "carrotman" -> "K8 TBT"
                    else -> "TBT"
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(metrics.dp(5f)))
                        .background(Color(0xFF243347))
                        .padding(horizontal = metrics.dp(6f), vertical = metrics.dp(2f)),
                ) {
                    Text(
                        text = tag,
                        color = HudColors.CyanGlow,
                        fontSize = metrics.sp(9f),
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            // Row 5: Speed Camera / Section Speed Warning Banner
            val camBg = if (cam.active) HudColors.AmberBg else Color(0xC01C2330)
            val camBorder = if (cam.active) HudColors.AmberWarn.copy(alpha = 0.85f) else Color.Transparent
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(metrics.dp(8f)))
                    .background(camBg)
                    .border(1.dp, camBorder, RoundedCornerShape(metrics.dp(8f)))
                    .padding(horizontal = metrics.dp(9f), vertical = metrics.dp(6f)),
                verticalArrangement = Arrangement.spacedBy(metrics.dp(4f)),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(metrics.dp(7f)),
                ) {
                    CameraBadgeIcon(active = cam.active, heightDp = metrics.dp(16f))
                    val camText = when {
                        cam.active && cam.type == "section" -> {
                            val avg = if (cam.sectionAvgKph > 0f) "평균 ${cam.sectionAvgKph.roundToInt()}" else ""
                            val rem = if (cam.distM > 0f) formatDistanceKorean(cam.distM) else ""
                            listOf("구간단속 ${cam.limitKph}", avg, rem).filter { it.isNotEmpty() }.joinToString(" · ")
                        }
                        cam.active -> {
                            val base = cam.label.ifBlank { "카메라 단속 경고 ${if (cam.limitKph > 0) "${cam.limitKph}km/h" else ""}" }
                            if (cam.distM > 0f) "$base (${cam.distM.toInt()}m)" else base
                        }
                        nav.roadLimitKph > 0 -> "단속 감시 중 · 제한 ${nav.roadLimitKph}km/h"
                        else -> "단속 카메라 감시 중"
                    }
                    Text(
                        text = camText,
                        color = if (cam.active) Color(0xFFFFE484) else HudColors.TextSecondary,
                        fontSize = metrics.sp(11f),
                        fontWeight = if (cam.active) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = ">",
                        color = if (cam.active) HudColors.AmberWarn else HudColors.TextMuted,
                        fontSize = metrics.sp(11f),
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (cam.active && cam.type == "section" && cam.sectionProgress > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(Color(0x55000000))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(cam.sectionProgress.coerceIn(0.04f, 1f))
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(2.dp))
                                .background(HudColors.AmberWarn)
                        )
                    }
                }
            }
        }

        // Optional Traffic Signal Countdown pill (from k8 carrotNavi.trafficSignal)
        val sig = nav.trafficSignal
        if (sig.visible && (sig.redOn || sig.greenOn)) {
            val isRed = sig.redOn
            val sec = if (isRed) sig.redRemainSec else sig.greenRemainSec
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (isRed) Color(0xD8501C1E) else Color(0xD815482E))
                    .border(1.dp, if (isRed) HudColors.RedError else HudColors.GreenEngaged, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (isRed) HudColors.RedError else HudColors.GreenEngaged)
                )
                Text(
                    text = if (isRed) "전방 적색 신호${if (sec > 0) " · ${sec}초 남음" else ""}" else "전방 녹색 신호${if (sec > 0) " · ${sec}초" else ""}",
                    color = HudColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        // Conditional NOA alert banner right under TBT card
        if (noa.alertText1.isNotBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(HudColors.BlueNoaBg)
                    .border(1.dp, HudColors.CyanActive.copy(alpha = 0.75f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(HudColors.CyanGlow))
                    Text(
                        text = noa.alertText1,
                        color = HudColors.CyanGlow,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
                if (noa.alertText2.isNotBlank()) {
                    Text(
                        text = noa.alertText2,
                        color = HudColors.TextPrimary.copy(alpha = 0.88f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Ultra-clean top horizontal TBT + Recommended Lanes banner for narrow split-screen (`COMPACT`),
 * keeping the ENTIRE middle 3D road & ego vehicle view unobstructed!
 */
@Composable
private fun CompactTopTbtBanner(
    frame: HudTelemetryFrame,
    metrics: HudLayoutMetrics,
    modifier: Modifier = Modifier,
) {
    val nav = frame.navi
    val cam = nav.camera
    val sig = nav.trafficSignal
    val noa = frame.noa

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = metrics.edgePad),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(metrics.dp(12f).coerceIn(10.dp, 20.dp)))
                .background(Color(0xDD111824))
                .border(1.dp, HudColors.GlassBorder, RoundedCornerShape(metrics.dp(12f).coerceIn(10.dp, 20.dp)))
                .padding(horizontal = metrics.dp(10f), vertical = metrics.dp(7f)),
            verticalArrangement = Arrangement.spacedBy(metrics.dp(6f)),
        ) {
            // Row 1: Primary TBT + inline 2nd TBT chip on the right!
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(metrics.dp(9f)),
            ) {
                TurnArrowIcon(turnType = nav.turnType, modifier = Modifier.size(metrics.dp(32f).coerceAtLeast(24.dp)))
                Column(modifier = Modifier.weight(1f)) {
                    val primaryDist = when {
                        !nav.active -> "경로 대기"
                        nav.turnType in listOf("straight", "none") && nav.distToTurnM <= 0f -> "직진 주행"
                        else -> formatDistanceKorean(nav.distToTurnM)
                    }
                    val subtitle = nav.tbtText.ifBlank { nav.roadName.ifBlank { "주행 차로 유지" } }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(metrics.dp(7f)),
                    ) {
                        Text(
                            text = primaryDist,
                            color = HudColors.TextPrimary,
                            fontSize = metrics.sp(20f),
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                        )
                        val arrPart = formatArrivalClock(nav.etaSec)
                        val etaPart = formatEtaKorean(nav.etaSec)
                        val miniEta = when {
                            etaPart.isNotEmpty() && arrPart.isNotEmpty() -> "$etaPart · ${arrPart.removeSuffix(" 도착")}"
                            etaPart.isNotEmpty() -> etaPart
                            else -> ""
                        }
                        if (miniEta.isNotEmpty()) {
                            Text(
                                text = miniEta,
                                color = HudColors.TextSecondary,
                                fontSize = metrics.sp(11.5f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Text(
                        text = subtitle,
                        color = HudColors.TextSecondary,
                        fontSize = metrics.sp(12.5f),
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Inline 2nd TBT compact pill on the right!
                if (nav.nextTurn.present && nav.nextTurn.distM > 0f) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(metrics.dp(7f).coerceIn(6.dp, 12.dp)))
                            .background(Color(0xB81C2636))
                            .border(1.dp, Color(0x553B4D66), RoundedCornerShape(metrics.dp(7f).coerceIn(6.dp, 12.dp)))
                            .padding(horizontal = metrics.dp(7f), vertical = metrics.dp(5f)),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(metrics.dp(4f)),
                    ) {
                        Text("다음", color = HudColors.CyanGlow, fontSize = metrics.sp(10f), fontWeight = FontWeight.ExtraBold)
                        TurnArrowIcon(turnType = nav.nextTurn.turnType, modifier = Modifier.size(metrics.dp(15f).coerceIn(12.dp, 28.dp)))
                        Text(
                            text = formatDistanceKorean(nav.nextTurn.distM),
                            color = HudColors.TextPrimary,
                            fontSize = metrics.sp(11.5f),
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                    }
                }
            }

            // Row 2: Slim Recommended Lanes Strip (`추천차로`) when active!
            if (nav.laneGuidance.present && nav.laneGuidance.count in 1..8) {
                RecommendedLanesStrip(
                    lg = nav.laneGuidance,
                    activeTurnType = nav.turnType,
                    metrics = metrics,
                    compact = true,
                )
            }
        }

        // Optional slim single-line alert ticker (ONLY when camera warning / traffic signal / NOA alert is active)
        if (cam.active) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(metrics.dp(8f).coerceIn(7.dp, 14.dp)))
                    .background(HudColors.AmberBg)
                    .border(1.dp, HudColors.AmberWarn.copy(alpha = 0.85f), RoundedCornerShape(metrics.dp(8f).coerceIn(7.dp, 14.dp)))
                    .padding(horizontal = metrics.dp(9f), vertical = metrics.dp(5f)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(metrics.dp(6f)),
            ) {
                CameraBadgeIcon(active = true)
                val camText = if (cam.type == "section") {
                    "구간단속 ${cam.limitKph}${if (cam.sectionAvgKph > 0f) " · 평균 ${cam.sectionAvgKph.roundToInt()}" else ""}"
                } else {
                    "${cam.label.ifBlank { "단속 ${cam.limitKph}km/h" }}${if (cam.distM > 0f) " (${cam.distM.toInt()}m)" else ""}"
                }
                Text(
                    text = camText,
                    color = Color(0xFFFFE484),
                    fontSize = metrics.sp(11.5f),
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        } else if (sig.visible && (sig.redOn || sig.greenOn)) {
            val isRed = sig.redOn
            val sec = if (isRed) sig.redRemainSec else sig.greenRemainSec
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(metrics.dp(8f).coerceIn(7.dp, 14.dp)))
                    .background(if (isRed) Color(0xD8501C1E) else Color(0xD815482E))
                    .border(1.dp, if (isRed) HudColors.RedError else HudColors.GreenEngaged, RoundedCornerShape(metrics.dp(8f).coerceIn(7.dp, 14.dp)))
                    .padding(horizontal = metrics.dp(9f), vertical = metrics.dp(4f)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(metrics.dp(6f)),
            ) {
                Box(Modifier.size(metrics.dp(9f).coerceIn(7.dp, 16.dp)).clip(CircleShape).background(if (isRed) HudColors.RedError else HudColors.GreenEngaged))
                Text(
                    text = if (isRed) "적색 신호${if (sec > 0) " · ${sec}초" else ""}" else "녹색 신호${if (sec > 0) " · ${sec}초" else ""}",
                    color = HudColors.TextPrimary,
                    fontSize = metrics.sp(11.5f),
                    fontWeight = FontWeight.Bold,
                )
            }
        } else if (noa.alertText1.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(metrics.dp(8f).coerceIn(7.dp, 14.dp)))
                    .background(HudColors.BlueNoaBg)
                    .border(1.dp, HudColors.CyanActive.copy(alpha = 0.75f), RoundedCornerShape(metrics.dp(8f).coerceIn(7.dp, 14.dp)))
                    .padding(horizontal = metrics.dp(9f), vertical = metrics.dp(5f)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(metrics.dp(6f)),
            ) {
                Box(Modifier.size(metrics.dp(7f).coerceIn(6.dp, 12.dp)).clip(CircleShape).background(HudColors.CyanGlow))
                Text(
                    text = noa.alertText1,
                    color = HudColors.CyanGlow,
                    fontSize = metrics.sp(11.5f),
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Korean Navigation Lane Guidance Strip (`추천차로`) rendering true per-lane vector direction arrows
 * from Naver/TMAP `turn_info` bitmasks (`0x01` U, `0x02` L, `0x04` SL, `0x08` S, `0x10` SR, `0x20` R)
 * with glowing blue highlight on recommended lane(s).
 */
@Composable
private fun RecommendedLanesStrip(
    lg: LaneGuidanceState,
    activeTurnType: String,
    metrics: HudLayoutMetrics,
    compact: Boolean = false,
) {
    val recSet = lg.recommendedLanes.ifEmpty { lg.available }.toSet()
    val highlightBit = when (activeTurnType) {
        "uturn" -> 0x01
        "left" -> 0x02 or 0x04
        "slight_left", "exit_left" -> 0x04 or 0x02
        "right" -> 0x20 or 0x10
        "slight_right", "exit_right" -> 0x10 or 0x20
        else -> 0x08
    }

    val hasCurrent = lg.currentLane in 1..lg.count
    val inRecommended = hasCurrent && recSet.contains(lg.currentLane)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xB80E141E))
            .border(1.dp, if (inRecommended) HudColors.GreenEngaged.copy(alpha = 0.65f) else Color(0x553B4D66), RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = if (hasCurrent) "추천차로 · 현재 ${lg.currentLane}차로" else "추천차로 안내",
                    color = if (inRecommended) HudColors.GreenEngaged else HudColors.CyanGlow,
                    fontSize = metrics.sp(10f),
                    fontWeight = FontWeight.Bold,
                )
                if (hasCurrent && lg.currentLaneSource == "can") {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color(0x5522D3EE))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = "CAN",
                            color = HudColors.CyanGlow,
                            fontSize = metrics.sp(8.5f),
                            fontWeight = FontWeight.ExtraBold,
                        )
                    }
                }
            }
            if (lg.distanceM > 0) {
                Text(
                    text = "${lg.distanceM}m 앞",
                    color = HudColors.TextSecondary,
                    fontSize = metrics.sp(10f),
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (laneIdx in 1..lg.count) {
                val recommended = recSet.contains(laneIdx)
                val isCurrent = lg.currentLane == laneIdx
                val bits = lg.turnInfo.getOrElse(laneIdx - 1) { if (recommended) highlightBit else 0x08 }
                val bg = when {
                    recommended && isCurrent -> Color(0xD815803D)
                    recommended -> Color(0xCC166ED8)
                    isCurrent -> Color(0xB825384E)
                    else -> Color(0x881F2836)
                }
                val borderCol = when {
                    isCurrent && recommended -> HudColors.GreenEngaged
                    isCurrent -> Color.White
                    recommended -> HudColors.CyanGlow
                    else -> Color(0x5542526A)
                }
                val cellH = (if (compact) metrics.dp(28f) else metrics.dp(32f)).coerceAtLeast(24.dp)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(cellH)
                        .clip(RoundedCornerShape(6.dp))
                        .background(bg)
                        .border(if (recommended || isCurrent) 1.4.dp else 1.dp, borderCol, RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    LaneDirectionArrowGlyph(
                        bits = bits,
                        recommended = recommended || isCurrent,
                        highlightBit = highlightBit,
                        modifier = Modifier.size(cellH * 0.72f),
                    )
                    if (isCurrent) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 2.dp, start = 6.dp, end = 6.dp)
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(if (recommended) Color(0xFF4ADE80) else HudColors.CyanGlow)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Draws combined multi-direction vector arrows inside a single lane cell based on Naver/TMAP
 * `turn_info` bit flags (matching k8 `hud_renderer.py:L1381-1386`).
 */
@Composable
private fun LaneDirectionArrowGlyph(
    bits: Int,
    recommended: Boolean,
    highlightBit: Int,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cx = w * 0.5f
        val bot = h * 0.86f
        val midY = h * 0.48f
        val top = h * 0.14f

        val activeBits = if (bits == 0) 0x08 else bits
        val primaryCol = if (recommended) Color.White else Color(0xFFA0B2C8)
        val dimCol = if (recommended) Color(0x99C4E4FF) else Color(0x6670829A)
        val mainStroke = Stroke(width = w * 0.11f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val dimStroke = Stroke(width = w * 0.085f, cap = StrokeCap.Round, join = StrokeJoin.Round)

        fun colorFor(bit: Int): Color = if (recommended && (bit and highlightBit) != 0) primaryCol else if (recommended) dimCol else primaryCol
        fun strokeFor(bit: Int): Stroke = if (recommended && (bit and highlightBit) != 0) mainStroke else dimStroke

        // 0x08 Straight
        if ((activeBits and 0x08) != 0) {
            val c = colorFor(0x08)
            val s = strokeFor(0x08)
            drawLine(c, Offset(cx, bot), Offset(cx, top + h * 0.08f), strokeWidth = s.width, cap = StrokeCap.Round)
            val head = Path().apply {
                moveTo(cx, top)
                lineTo(cx - w * 0.16f, top + h * 0.22f)
                lineTo(cx + w * 0.16f, top + h * 0.22f)
                close()
            }
            drawPath(head, c)
        }
        // 0x02 Left Turn
        if ((activeBits and 0x02) != 0) {
            val c = colorFor(0x02)
            val s = strokeFor(0x02)
            val p = Path().apply {
                moveTo(cx, bot)
                lineTo(cx, midY)
                lineTo(w * 0.24f, midY)
            }
            drawPath(p, c, style = s)
            val head = Path().apply {
                moveTo(w * 0.10f, midY)
                lineTo(w * 0.30f, midY - h * 0.16f)
                lineTo(w * 0.30f, midY + h * 0.16f)
                close()
            }
            drawPath(head, c)
        }
        // 0x20 Right Turn
        if ((activeBits and 0x20) != 0) {
            val c = colorFor(0x20)
            val s = strokeFor(0x20)
            val p = Path().apply {
                moveTo(cx, bot)
                lineTo(cx, midY)
                lineTo(w * 0.76f, midY)
            }
            drawPath(p, c, style = s)
            val head = Path().apply {
                moveTo(w * 0.90f, midY)
                lineTo(w * 0.70f, midY - h * 0.16f)
                lineTo(w * 0.70f, midY + h * 0.16f)
                close()
            }
            drawPath(head, c)
        }
        // 0x04 Toward Left
        if ((activeBits and 0x04) != 0) {
            val c = colorFor(0x04)
            val s = strokeFor(0x04)
            val p = Path().apply {
                moveTo(cx, bot)
                lineTo(cx, h * 0.56f)
                lineTo(w * 0.24f, h * 0.24f)
            }
            drawPath(p, c, style = s)
            val head = Path().apply {
                moveTo(w * 0.14f, h * 0.15f)
                lineTo(w * 0.36f, h * 0.19f)
                lineTo(w * 0.21f, h * 0.36f)
                close()
            }
            drawPath(head, c)
        }
        // 0x10 Toward Right
        if ((activeBits and 0x10) != 0) {
            val c = colorFor(0x10)
            val s = strokeFor(0x10)
            val p = Path().apply {
                moveTo(cx, bot)
                lineTo(cx, h * 0.56f)
                lineTo(w * 0.76f, h * 0.24f)
            }
            drawPath(p, c, style = s)
            val head = Path().apply {
                moveTo(w * 0.86f, h * 0.15f)
                lineTo(w * 0.64f, h * 0.19f)
                lineTo(w * 0.79f, h * 0.36f)
                close()
            }
            drawPath(head, c)
        }
        // 0x01 U-Turn
        if ((activeBits and 0x01) != 0) {
            val c = colorFor(0x01)
            val s = strokeFor(0x01)
            val p = Path().apply {
                moveTo(w * 0.68f, bot)
                lineTo(w * 0.68f, h * 0.38f)
                cubicTo(w * 0.68f, h * 0.16f, w * 0.30f, h * 0.16f, w * 0.30f, h * 0.38f)
                lineTo(w * 0.30f, h * 0.64f)
            }
            drawPath(p, c, style = s)
            val head = Path().apply {
                moveTo(w * 0.30f, h * 0.80f)
                lineTo(w * 0.16f, h * 0.58f)
                lineTo(w * 0.44f, h * 0.58f)
                close()
            }
            drawPath(head, c)
        }
    }
}

@Composable
fun BlindspotEdgeOverlay(
    leftActive: Boolean,
    rightActive: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier) {
        if (leftActive) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .width(26.dp)
                    .height(260.dp)
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(Color(0x88FF7A2F), Color.Transparent)
                        )
                    )
            )
            BlindspotWarningPill(
                text = "좌측 사각지대",
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 18.dp, bottom = 78.dp),
            )
        }
        if (rightActive) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(26.dp)
                    .height(260.dp)
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(Color.Transparent, Color(0x88FF7A2F))
                        )
                    )
            )
            BlindspotWarningPill(
                text = "우측 사각지대",
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 184.dp, bottom = 78.dp),
            )
        }
    }
}

@Composable
private fun BlindspotWarningPill(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xDC5C2410))
            .border(1.dp, Color(0xEEFF883A), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Canvas(modifier = Modifier.size(16.dp)) {
            val tri = Path().apply {
                moveTo(size.width * 0.5f, 1f)
                lineTo(1f, size.height - 1f)
                lineTo(size.width - 1f, size.height - 1f)
                close()
            }
            drawPath(tri, color = HudColors.AmberWarn)
            drawLine(
                color = Color(0xFF1C1610),
                start = Offset(size.width * 0.5f, size.height * 0.34f),
                end = Offset(size.width * 0.5f, size.height * 0.66f),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = Color(0xFF1C1610),
                radius = 1.2.dp.toPx(),
                center = Offset(size.width * 0.5f, size.height * 0.82f),
            )
        }
        Text(
            text = text,
            color = Color(0xFFFFCE9E),
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun CameraBadgeIcon(active: Boolean, heightDp: androidx.compose.ui.unit.Dp = 18.dp) {
    Canvas(modifier = Modifier.size(width = heightDp * 1.22f, height = heightDp)) {
        val bg = if (active) HudColors.AmberWarn else HudColors.AmberWarn.copy(alpha = 0.8f)
        drawRoundRect(
            color = bg,
            topLeft = Offset.Zero,
            size = size,
            cornerRadius = CornerRadius(size.height * 0.22f, size.height * 0.22f),
        )
        drawCircle(
            color = Color(0xFF181C24),
            radius = size.minDimension * 0.28f,
            center = Offset(size.width * 0.5f, size.height * 0.5f),
        )
    }
}

@Composable
private fun TurnArrowIcon(turnType: String, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val cx = size.width * 0.5f
        val w = size.width
        val h = size.height
        val col = Color(0xFFF2F8FF)
        val ghost = Color(0x888294AF)
        val stroke = Stroke(width = w * 0.14f, cap = StrokeCap.Round, join = StrokeJoin.Round)

        when (turnType) {
            "exit_right", "slight_right" -> {
                drawLine(ghost, Offset(cx - w * 0.14f, h * 0.84f), Offset(cx - w * 0.14f, h * 0.22f), strokeWidth = w * 0.13f, cap = StrokeCap.Round)
                val p = Path().apply {
                    moveTo(cx - w * 0.14f, h * 0.84f)
                    lineTo(cx - w * 0.14f, h * 0.52f)
                    lineTo(w * 0.74f, h * 0.24f)
                }
                drawPath(p, col, style = stroke)
                val head = Path().apply {
                    moveTo(w * 0.86f, h * 0.14f)
                    lineTo(w * 0.56f, h * 0.17f)
                    lineTo(w * 0.78f, h * 0.42f)
                    close()
                }
                drawPath(head, col)
            }
            "exit_left", "slight_left" -> {
                drawLine(ghost, Offset(cx + w * 0.14f, h * 0.84f), Offset(cx + w * 0.14f, h * 0.22f), strokeWidth = w * 0.13f, cap = StrokeCap.Round)
                val p = Path().apply {
                    moveTo(cx + w * 0.14f, h * 0.84f)
                    lineTo(cx + w * 0.14f, h * 0.52f)
                    lineTo(w * 0.26f, h * 0.24f)
                }
                drawPath(p, col, style = stroke)
                val head = Path().apply {
                    moveTo(w * 0.14f, h * 0.14f)
                    lineTo(w * 0.44f, h * 0.17f)
                    lineTo(w * 0.22f, h * 0.42f)
                    close()
                }
                drawPath(head, col)
            }
            "right" -> {
                val p = Path().apply {
                    moveTo(w * 0.30f, h * 0.84f)
                    lineTo(w * 0.30f, h * 0.38f)
                    lineTo(w * 0.72f, h * 0.38f)
                }
                drawPath(p, col, style = stroke)
                val head = Path().apply {
                    moveTo(w * 0.88f, h * 0.38f)
                    lineTo(w * 0.62f, h * 0.18f)
                    lineTo(w * 0.62f, h * 0.58f)
                    close()
                }
                drawPath(head, col)
            }
            "left" -> {
                val p = Path().apply {
                    moveTo(w * 0.70f, h * 0.84f)
                    lineTo(w * 0.70f, h * 0.38f)
                    lineTo(w * 0.28f, h * 0.38f)
                }
                drawPath(p, col, style = stroke)
                val head = Path().apply {
                    moveTo(w * 0.12f, h * 0.38f)
                    lineTo(w * 0.38f, h * 0.18f)
                    lineTo(w * 0.38f, h * 0.58f)
                    close()
                }
                drawPath(head, col)
            }
            "uturn" -> {
                val p = Path().apply {
                    moveTo(w * 0.68f, h * 0.84f)
                    lineTo(w * 0.68f, h * 0.34f)
                    cubicTo(w * 0.68f, h * 0.14f, w * 0.30f, h * 0.14f, w * 0.30f, h * 0.36f)
                    lineTo(w * 0.30f, h * 0.62f)
                }
                drawPath(p, col, style = stroke)
                val head = Path().apply {
                    moveTo(w * 0.30f, h * 0.80f)
                    lineTo(w * 0.14f, h * 0.56f)
                    lineTo(w * 0.46f, h * 0.56f)
                    close()
                }
                drawPath(head, col)
            }
            else -> {
                drawLine(col, Offset(cx, h * 0.84f), Offset(cx, h * 0.34f), strokeWidth = w * 0.15f, cap = StrokeCap.Round)
                val head = Path().apply {
                    moveTo(cx, h * 0.12f)
                    lineTo(cx - w * 0.26f, h * 0.42f)
                    lineTo(cx + w * 0.26f, h * 0.42f)
                    close()
                }
                drawPath(head, col)
            }
        }
    }
}
