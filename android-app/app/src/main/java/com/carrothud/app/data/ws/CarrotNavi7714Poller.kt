package com.carrothud.app.data.ws

import com.carrothud.app.data.model.LaneGuidanceState
import com.carrothud.app.data.model.NextTurnState
import com.carrothud.app.data.model.RoutePoint2D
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
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.sin

/**
 * Extra Naver/TMAP navigation fields present on Comma 4's port 7714 `/api/navi/latest`
 * that are omitted from port 7000's compact binary subset — most notably per-lane
 * `lane_current.turn_info` direction bitmasks (`[2, 40]` -> left, straight+right!) and
 * full 72-point `route.polyline`.
 */
data class CarrotNavi7714Extra(
    val updatedAtMs: Long = 0L,
    val laneCount: Int = 0,
    val laneDistanceM: Int = 0,
    val laneVisible: Boolean = false,
    val laneAvailable: List<Int> = emptyList(),
    val laneTurnInfo: List<Int> = emptyList(),
    val laneEtcInfo: List<Int> = emptyList(),
    val nextTurn: NextTurnState = NextTurnState(),
    val routePath: List<RoutePoint2D> = emptyList(),
    val vehicleRoadName: String = "",
)

/**
 * Lightweight 1Hz HTTP poller against `http://<comma-host>:7714/api/navi/latest`.
 * Fails silently when port 7714 is unavailable (e.g. offline Mock server).
 */
class CarrotNavi7714Poller {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(1500, TimeUnit.MILLISECONDS)
        .build()

    private val _extra = MutableStateFlow(CarrotNavi7714Extra())
    val extra: StateFlow<CarrotNavi7714Extra> = _extra.asStateFlow()

    private var job: Job? = null
    private var activeHost: String? = null

    fun startForWsUrl(wsUrl: String) {
        val host = extractHost(wsUrl)
        if (host.isNullOrBlank() || host == "127.0.0.1" || host == "10.0.2.2") {
            // Skip polling loopback unless explicitly running on a Comma host
            if (host == activeHost) return
            stop()
            return
        }
        if (host == activeHost && job?.isActive == true) return
        stop()
        activeHost = host
        val targetUrl = "http://$host:7714/api/navi/latest"
        job = scope.launch {
            while (isActive) {
                try {
                    val req = Request.Builder().url(targetUrl).build()
                    http.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body?.string()
                            if (!body.isNullOrBlank()) {
                                parse7714Json(body, System.currentTimeMillis())?.let { parsed ->
                                    _extra.value = parsed
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Port 7714 unreachable or off; keep silent and retry gently
                }
                delay(1000L)
            }
        }
    }

    fun stop() {
        activeHost = null
        job?.cancel()
        job = null
        _extra.value = CarrotNavi7714Extra()
    }

    companion object {
        internal fun extractHost(url: String): String? {
            val cleaned = url.trim()
            val afterScheme = cleaned.substringAfter("://", cleaned)
            val authority = afterScheme.substringBefore('/')
            val host = authority.substringBefore(':').trim()
            return host.takeIf { it.isNotEmpty() }
        }

        internal fun parse7714Json(raw: String, nowMs: Long): CarrotNavi7714Extra? {
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val items = root.optJSONObject("items") ?: return null

            // Lane current (with turn_info bitmasks!)
            val laneItem = items.optJSONObject("json:lane_current")
            val lanePresent = laneItem?.optBoolean("present", false) == true
            val laneVal = if (lanePresent) laneItem?.optJSONObject("value") else null
            val laneCount = laneVal?.optInt("count", 0) ?: 0
            val laneDist = laneVal?.optInt("distance_m", 0) ?: 0
            val laneVisible = laneVal?.optBoolean("visible", false) == true
            val laneAvail = jsonIntList(laneVal?.optJSONArray("available"))
            val laneTurnInfo = jsonIntList(laneVal?.optJSONArray("turn_info"))
            val laneEtcInfo = jsonIntList(laneVal?.optJSONArray("etc_info"))

            // Guidance next (2nd TBT)
            val gnItem = items.optJSONObject("json:guidance_next")
            val gnPresent = gnItem?.optBoolean("present", false) == true
            val gnVal = if (gnPresent) gnItem?.optJSONObject("value") else null
            val nextTurn = if (gnVal != null) {
                NextTurnState(
                    present = true,
                    turnType = CompactStateDecoder.mapTbtTurnCodeStatic(gnVal.optInt("turn_type", -1)),
                    distM = gnVal.optDouble("distance_m", 0.0).toFloat().coerceAtLeast(0f),
                    text = gnVal.optString("main_text", "")
                        .ifBlank { gnVal.optString("near_direction", "") }
                        .ifBlank { gnVal.optString("road_name", "") },
                )
            } else {
                NextTurnState()
            }

            // Vehicle pose + full 72-pt route polyline -> vehicle-frame 2D path
            val vehItem = items.optJSONObject("json:vehicle")
            val vehVal = if (vehItem?.optBoolean("present", false) == true) vehItem.optJSONObject("value") else null
            val vehRoad = vehVal?.optString("road_name", "") ?: ""
            val routeItem = items.optJSONObject("json:route")
            val routeVal = if (routeItem?.optBoolean("present", false) == true) routeItem.optJSONObject("value") else null
            val routePath = if (vehVal != null && routeVal != null) {
                val lat0 = vehVal.optDouble("lat", Double.NaN)
                val lon0 = vehVal.optDouble("lon", Double.NaN)
                val hdg = vehVal.optDouble("heading_deg", Double.NaN)
                val poly = routeVal.optJSONArray("polyline")
                if (lat0.isFinite() && lon0.isFinite() && hdg.isFinite() && poly != null && poly.length() >= 2) {
                    val coords = ArrayList<Pair<Double, Double>>(poly.length())
                    for (i in 0 until poly.length()) {
                        val pt = poly.optJSONObject(i) ?: continue
                        val lt = pt.optDouble("lat", Double.NaN)
                        val ln = pt.optDouble("lon", Double.NaN)
                        if (lt.isFinite() && ln.isFinite()) coords.add(lt to ln)
                    }
                    projectPolylineToVehicleFrame(lat0, lon0, hdg, coords)
                } else {
                    emptyList()
                }
            } else {
                emptyList()
            }

            return CarrotNavi7714Extra(
                updatedAtMs = nowMs,
                laneCount = laneCount,
                laneDistanceM = laneDist,
                laneVisible = laneVisible,
                laneAvailable = laneAvail,
                laneTurnInfo = laneTurnInfo,
                laneEtcInfo = laneEtcInfo,
                nextTurn = nextTurn,
                routePath = routePath,
                vehicleRoadName = vehRoad,
            )
        }

        private fun jsonIntList(arr: JSONArray?): List<Int> {
            if (arr == null) return emptyList()
            return List(arr.length()) { i -> arr.optInt(i, 0) }
        }

        /**
         * Projects WGS84 (lat, lon) polyline points into HUD vehicle coordinates
         * (`+X = forward m`, `+Y = left m`) using ego GPS + headingDeg (clockwise from North).
         */
        fun projectPolylineToVehicleFrame(
            lat0: Double,
            lon0: Double,
            headingDeg: Double,
            coords: List<Pair<Double, Double>>,
        ): List<RoutePoint2D> {
            if (coords.size < 2 || !lat0.isFinite() || !lon0.isFinite() || !headingDeg.isFinite()) return emptyList()
            val rad = Math.toRadians(headingDeg)
            val cosH = cos(rad)
            val sinH = sin(rad)
            val cosLat = cos(Math.toRadians(lat0))
            val out = ArrayList<RoutePoint2D>(36)
            var lastX = -999f
            var lastY = -999f
            for ((lat, lon) in coords) {
                val dNorth = (lat - lat0) * 111_320.0
                val dEast = (lon - lon0) * 111_320.0 * cosLat
                val xCar = (dNorth * cosH + dEast * sinH).toFloat()
                val yCar = (dNorth * sinH - dEast * cosH).toFloat()
                if (xCar < -8f || xCar > 210f || kotlin.math.abs(yCar) > 95f) continue
                // Skip nearly duplicate points < 2m apart
                val dx = xCar - lastX
                val dy = yCar - lastY
                if (out.isNotEmpty() && dx * dx + dy * dy < 4f) continue
                out.add(RoutePoint2D(xCar, yCar))
                lastX = xCar
                lastY = yCar
                if (out.size >= 40) break
            }
            return out
        }

        /**
         * Resolves 1-indexed recommended lanes from k8 `available` bitmasks, `etcInfo` (0x80),
         * OR by matching `turnInfo` direction bits (0x01 U, 0x02 L, 0x04 SL, 0x08 S, 0x10 SR, 0x20 R)
         * against the current navigation maneuver `turnType`!
         */
        fun resolveRecommendedLanes(
            count: Int,
            available: List<Int>,
            etcInfo: List<Int>,
            turnInfo: List<Int>,
            turnType: String,
        ): List<Int> {
            if (count <= 0) return emptyList()

            // 1. Explicit non-zero `available` per-lane masks (e.g. [0, 8, 8, 0] -> [2, 3])
            if (available.size == count && available.any { it > 0 }) {
                return available.mapIndexedNotNull { idx, mask -> if (mask > 0) idx + 1 else null }
            }
            if (available.isNotEmpty() && available.size != count && available.all { it in 1..count }) {
                return available.distinct().sorted()
            }

            // 2. Explicit k8 `etcInfo` 0x80 recommended bit
            if (etcInfo.size == count && etcInfo.any { (it and 0x80) != 0 }) {
                return etcInfo.mapIndexedNotNull { idx, v -> if ((v and 0x80) != 0) idx + 1 else null }
            }

            // 3. Match `turnInfo` direction bits against current TBT maneuver!
            if (turnInfo.size == count && turnInfo.any { it > 0 }) {
                val targetMask = when (turnType) {
                    "uturn" -> 0x01
                    "left" -> 0x02 or 0x04
                    "slight_left", "exit_left" -> 0x04 or 0x02
                    "right" -> 0x20 or 0x10
                    "slight_right", "exit_right" -> 0x10 or 0x20
                    "straight" -> 0x08
                    else -> 0
                }
                if (targetMask != 0) {
                    val matched = turnInfo.mapIndexedNotNull { idx, bits ->
                        if ((bits and targetMask) != 0) idx + 1 else null
                    }
                    if (matched.isNotEmpty()) return matched
                }
                // Fallback for highway exits when only straight bits are marked: pick edge lane
                if (turnType == "exit_right") return listOf(count)
                if (turnType == "exit_left") return listOf(1)
            }
            return emptyList()
        }

        fun mergeLaneGuidance(
            base: LaneGuidanceState,
            extra: CarrotNavi7714Extra,
            turnType: String,
        ): LaneGuidanceState {
            val count = if (extra.laneCount > 0) extra.laneCount else base.count
            val avail = if (extra.laneAvailable.isNotEmpty()) extra.laneAvailable else base.available
            val tInfo = if (extra.laneTurnInfo.isNotEmpty()) extra.laneTurnInfo else base.turnInfo
            val distM = if (extra.laneDistanceM > 0) extra.laneDistanceM else base.distanceM
            val visible = extra.laneVisible || base.present
            val rec = resolveRecommendedLanes(count, avail, extra.laneEtcInfo, tInfo, turnType)
            val present = visible && count > 0 && (tInfo.isNotEmpty() || rec.isNotEmpty())
            return LaneGuidanceState(
                present = present,
                count = count,
                currentLane = base.currentLane,
                available = avail,
                turnInfo = tInfo,
                recommendedLanes = rec,
                distanceM = distM,
            )
        }
    }
}
