package com.carrothud.app.navi

import com.carrothud.app.data.model.SpeedCameraState
import kotlin.math.roundToInt

/**
 * Snapshot parsed from an active Naver Map (com.nhn.android.nmap) navigation notification.
 * Used as an optional fallback when CarrotPilot k8's external monitor `carrotNavi` (port 7714) is inactive.
 */
data class NaverNaviSnapshot(
    val active: Boolean = false,
    val updatedAtMs: Long = 0L,
    val turnType: String = "straight",
    val distToTurnM: Float = 0f,
    val roadName: String = "",
    val tbtText: String = "",
    val roadLimitKph: Int = 0,
    val etaSec: Int = 0,
    val remainDistM: Int = 0,
    val camera: SpeedCameraState = SpeedCameraState(),
    val rawSummary: String = "",
)

/**
 * Pure-Kotlin Korean notification parser for Naver Map / Naver Navi (`com.nhn.android.nmap`).
 * Designed for 100% deterministic JVM unit testing without Android framework dependencies.
 */
object NaverNaviParser {

    private val DIST_REGEX = Regex("""(\d+(?:\.\d+)?)\s*(km(?!\s*/\s*h)|m(?![a-z/])|킬로미터|미터)""", RegexOption.IGNORE_CASE)
    private val REMAIN_DIST_REGEX = Regex("""(?:남은\s*거리\s*|총\s*)?(\d+(?:\.\d+)?)\s*(km(?!\s*/\s*h)|m(?![a-z/]))\s*(?:남음|남았)""", RegexOption.IGNORE_CASE)
    private val HOUR_MIN_REGEX = Regex("""(\d+)\s*시간\s*(\d+)?\s*분?""")
    private val MIN_ONLY_REGEX = Regex("""(\d+)\s*분(?:\s*(?:남음|소요|예상))?""")
    private val LIMIT_KPH_REGEX = Regex("""\b(30|40|50|60|70|80|90|100|110|120)\s*(?:km/h|km|킬로)?\b""", RegexOption.IGNORE_CASE)

    /**
     * Parses combined notification text chunks (title, text, bigText, subText, RemoteViews text views)
     * into a structured [NaverNaviSnapshot].
     */
    fun parse(texts: List<String>, nowMs: Long): NaverNaviSnapshot? {
        val cleaned = texts
            .map { it.replace('\n', ' ').replace(Regex("""\s+"""), " ").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (cleaned.isEmpty()) return null

        val joined = cleaned.joinToString(" | ")
        // Ignore non-navigation Naver Map notifications (promotions, download progress, place reviews)
        val looksLikeNav = containsAny(
            joined,
            "좌회전", "우회전", "직진", "유턴", "U턴", "진출", "출구", "분기", "IC", "JC", "TG",
            "방면", "단속", "카메라", "어린이보호", "스쿨존", "방지턱", "경로", "안내", "남음", "도착", "m", "km"
        )
        if (!looksLikeNav) return null

        val turnType = parseTurnType(joined)
        val remainDistM = parseRemainingDistanceM(joined)
        val distToTurnM = parseTurnDistanceM(cleaned, remainDistM)
        val etaSec = parseEtaSeconds(joined)
        val camera = parseCameraInfo(cleaned, joined)
        val roadLimit = if (camera.active && camera.limitKph > 0) camera.limitKph else parseRoadLimit(joined)
        val (roadName, tbtText) = parseRoadAndTbt(cleaned, turnType)

        return NaverNaviSnapshot(
            active = true,
            updatedAtMs = nowMs,
            turnType = turnType,
            distToTurnM = distToTurnM,
            roadName = roadName,
            tbtText = tbtText,
            roadLimitKph = roadLimit,
            etaSec = etaSec,
            remainDistM = remainDistM,
            camera = camera,
            rawSummary = joined.take(120),
        )
    }

    internal fun parseTurnType(text: String): String {
        val lower = text.lowercase()
        return when {
            containsAny(lower, "유턴", "u턴", "u-turn") -> "uturn"
            containsAny(lower, "오른쪽 고속도로 출구", "우측 고속도로 출구", "우측 진출", "오른쪽 진출", "우측 분기", "오른쪽 램프", "오른쪽 출구", "우측 출구") -> "exit_right"
            containsAny(lower, "왼쪽 고속도로 출구", "좌측 고속도로 출구", "좌측 진출", "왼쪽 진출", "좌측 분기", "왼쪽 램프", "왼쪽 출구", "좌측 출구") -> "exit_left"
            containsAny(lower, "우회전", "오른쪽 회전") -> "right"
            containsAny(lower, "좌회전", "왼쪽 회전") -> "left"
            containsAny(lower, "오른쪽 방향", "우측 방향", "오른쪽 차로", "우측 차로", "오른쪽 도로", "회전교차로") -> "slight_right"
            containsAny(lower, "왼쪽 방향", "좌측 방향", "왼쪽 차로", "좌측 차로", "왼쪽 도로") -> "slight_left"
            else -> "straight"
        }
    }

    private fun parseRemainingDistanceM(text: String): Int {
        val m = REMAIN_DIST_REGEX.find(text) ?: return 0
        val value = m.groupValues[1].toFloatOrNull() ?: return 0
        val unit = m.groupValues[2].lowercase()
        return if (unit.startsWith("k")) (value * 1000f).roundToInt() else value.roundToInt()
    }

    private fun parseTurnDistanceM(chunks: List<String>, remainDistM: Int): Float {
        // Prefer the distance found in the primary TBT chunk (excluding "남음" total distance and camera chunks)
        for (chunk in chunks) {
            if (chunk.contains("남음") || chunk.contains("도착")) continue
            if (containsAny(chunk, "단속", "카메라", "어린이보호", "스쿨존", "방지턱")) continue
            val m = DIST_REGEX.find(chunk) ?: continue
            val meters = toMeters(m)
            if (meters > 0f && meters.roundToInt() != remainDistM) {
                return meters
            }
        }
        // Fallback: scan all chunks for any turn-like distance under 50km
        for (chunk in chunks) {
            if (chunk.contains("남음")) continue
            val m = DIST_REGEX.find(chunk) ?: continue
            val meters = toMeters(m)
            if (meters in 1f..50_000f) return meters
        }
        return 0f
    }

    private fun parseEtaSeconds(text: String): Int {
        HOUR_MIN_REGEX.find(text)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: 0
            val min = m.groupValues[2].toIntOrNull() ?: 0
            if (h > 0 || min > 0) return h * 3600 + min * 60
        }
        MIN_ONLY_REGEX.find(text)?.let { m ->
            val min = m.groupValues[1].toIntOrNull() ?: 0
            if (min in 1..1440) return min * 60
        }
        return 0
    }

    private fun parseCameraInfo(chunks: List<String>, joined: String): SpeedCameraState {
        val camChunk = chunks.firstOrNull {
            containsAny(it, "단속", "카메라", "어린이보호", "스쿨존", "방지턱", "구간단속", "이동식")
        } ?: if (containsAny(joined, "단속", "카메라", "어린이보호", "스쿨존", "방지턱")) joined else return SpeedCameraState()

        val type = when {
            containsAny(camChunk, "어린이보호", "스쿨존") -> "school_zone"
            containsAny(camChunk, "방지턱") -> "bump"
            containsAny(camChunk, "구간단속") -> "section"
            containsAny(camChunk, "신호") -> "signal"
            else -> "speed"
        }
        val limit = LIMIT_KPH_REGEX.find(camChunk)?.groupValues?.get(1)?.toIntOrNull()
            ?: if (type == "school_zone") 30 else 0
        val distM = DIST_REGEX.find(camChunk)?.let { toMeters(it) } ?: 0f
        val label = when {
            type == "school_zone" -> "어린이보호구역 ${if (limit > 0) "${limit}km/h" else "주의"}"
            type == "bump" -> "전방 과속방지턱 주의"
            type == "section" -> "구간단속 ${if (limit > 0) "${limit}km/h" else "주의"}"
            type == "signal" -> "신호·과속단속 ${if (limit > 0) "${limit}km/h" else ""}".trim()
            else -> "과속단속 ${if (limit > 0) "${limit}km/h" else "주의"}"
        }
        return SpeedCameraState(
            active = true,
            type = type,
            limitKph = limit,
            distM = distM,
            label = label,
        )
    }

    private fun parseRoadLimit(text: String): Int {
        if (!containsAny(text, "제한", "단속", "km/h", "스쿨존", "어린이보호")) return 0
        return LIMIT_KPH_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun parseRoadAndTbt(chunks: List<String>, turnType: String): Pair<String, String> {
        val descriptive = chunks.firstOrNull { chunk ->
            !chunk.contains("남음") &&
                !chunk.contains("도착") &&
                !containsAny(chunk, "단속", "카메라", "방지턱") &&
                chunk.replace(DIST_REGEX, "").trim().length >= 2
        } ?: ""

        val cleanedTbt = descriptive
            .replace(DIST_REGEX, "")
            .replace("앞", "")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .ifBlank { defaultTurnLabel(turnType) }

        val roadName = chunks.firstOrNull {
            containsAny(it, "고속도로", "대로", "로", "길", "IC", "JC", "분기점") &&
                !it.contains("남음") &&
                !containsAny(it, "단속", "카메라")
        }?.replace(DIST_REGEX, "")?.trim()?.take(24) ?: "네이버내비 안내"

        return roadName to cleanedTbt.take(28)
    }

    private fun defaultTurnLabel(turnType: String): String = when (turnType) {
        "exit_right" -> "우측 고속도로 출구"
        "exit_left" -> "좌측 고속도로 출구"
        "right" -> "우회전"
        "left" -> "좌회전"
        "slight_right" -> "오른쪽 방향"
        "slight_left" -> "왼쪽 방향"
        "uturn" -> "유턴"
        else -> "경로 직진"
    }

    private fun toMeters(match: MatchResult): Float {
        val v = match.groupValues[1].toFloatOrNull() ?: return 0f
        val unit = match.groupValues[2].lowercase()
        return if (unit.startsWith("k") || unit.contains("킬로")) v * 1000f else v
    }

    private fun containsAny(haystack: String, vararg needles: String): Boolean {
        return needles.any { haystack.contains(it, ignoreCase = true) }
    }
}
