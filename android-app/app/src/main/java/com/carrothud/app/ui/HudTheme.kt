package com.carrothud.app.ui

import androidx.compose.ui.graphics.Color
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object HudColors {
    val AsphaltBg = Color(0xFF0D1016)
    val GlassSurface = Color(0xD8141A24)
    val GlassCard = Color(0xDE161D28)
    val GlassBorder = Color(0x9942526A)
    val Divider = Color(0x883D4C62)

    val TextPrimary = Color(0xFFF4F8FF)
    val TextSecondary = Color(0xFFA8B9D0)
    val TextMuted = Color(0xFF7A8BA2)

    val CyanActive = Color(0xFF2CA8FF)
    val CyanGlow = Color(0xFF6CD2FF)
    val GreenEngaged = Color(0xFF32E67C)
    val GreenBadgeBg = Color(0xDD185638)
    val OrangeLead = Color(0xFFFF8644)
    val AmberWarn = Color(0xFFF5C542)
    val AmberBg = Color(0xDC4E3A12)
    val RedLimit = Color(0xFFE43038)
    val RedError = Color(0xFFFF4D4F)
    val BlueNoaBg = Color(0xDD16345C)
}

internal fun formatDistanceKorean(meters: Float): String {
    val m = meters.toInt().coerceAtLeast(0)
    return when {
        m >= 1000 -> String.format("%.1f km", meters / 1000f)
        m >= 10 -> "$m m"
        else -> "진입 중"
    }
}

internal fun formatRemainDist(meters: Int): String {
    if (meters <= 0) return ""
    return if (meters >= 1000) String.format("%.1fkm", meters / 1000f) else "${meters}m"
}

internal fun formatEtaKorean(sec: Int): String {
    if (sec <= 0) return ""
    val mins = (sec + 30) / 60
    return if (mins >= 60) "${mins / 60}시간 ${mins % 60}분" else "약 ${mins.coerceAtLeast(1)}분"
}

internal fun formatArrivalClock(etaSec: Int, nowMs: Long = System.currentTimeMillis()): String {
    if (etaSec <= 0) return ""
    val arrival = Date(nowMs + etaSec * 1000L)
    val fmt = SimpleDateFormat("HH:mm", Locale.KOREA)
    return "${fmt.format(arrival)} 도착"
}
