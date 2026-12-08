package com.carrothud.app.navi

import com.carrothud.app.data.model.HudTelemetryFrame
import com.carrothud.app.data.model.NaviState
import com.carrothud.app.data.model.SpeedCameraState
import com.carrothud.app.data.ws.CanLanePositionFusion
import com.carrothud.app.data.ws.CanSurroundObjectFusion
import com.carrothud.app.data.ws.CarrotNavi7714Extra
import com.carrothud.app.data.ws.CarrotNavi7714Poller
import com.carrothud.app.data.ws.RawCanCarStateSnapshot

/**
 * Hybrid Navigation Fusion Engine (CarrotPilot k8 External Monitor `carrotNavi` FIRST!).
 *
 * 1. Enriches `carrotNavi` with port-7714 `lane_current.turn_info` direction bitmasks,
 *    2nd TBT (`guidance_next`), and full 72-pt GPS `route.polyline` when fresh (<= 6s).
 * 2. Keeps structured `carrot_navi` as #1 priority.
 * 3. Falls back to optional Android Naver notification listener or CarrotMan OEM when `carrot_navi` is absent.
 */
object NavigationFusionEngine {

    const val NAVER_FRESH_WINDOW_MS = 3_500L
    const val EXTRA_7714_FRESH_WINDOW_MS = 6_000L

    fun fuse(
        frame: HudTelemetryFrame,
        naver: NaverNaviSnapshot,
        enableNotificationFallback: Boolean = true,
        extra7714: CarrotNavi7714Extra = CarrotNavi7714Extra(),
        rawCan: RawCanCarStateSnapshot = RawCanCarStateSnapshot(),
        nowMs: Long = System.currentTimeMillis(),
        surroundFusion: CanSurroundObjectFusion? = null,
    ): HudTelemetryFrame {
        fun applyCanFusions(base: HudTelemetryFrame): HudTelemetryFrame {
            val laneFused = CanLanePositionFusion.fuse(base, rawCan, nowMs)
            return surroundFusion?.fuse(laneFused, rawCan, nowMs) ?: laneFused
        }

        var cm = frame.navi

        // Enrich k8 `carrot_navi` with rich port-7714 lane turn_info bitmasks + 72-pt polyline + nextTurn!
        val extraFresh = extra7714.updatedAtMs > 0L && (nowMs - extra7714.updatedAtMs) in 0L..EXTRA_7714_FRESH_WINDOW_MS
        if (cm.active && extraFresh) {
            val mergedLane = CarrotNavi7714Poller.mergeLaneGuidance(cm.laneGuidance, extra7714, cm.turnType)
            val mergedNext = if (cm.nextTurn.present) cm.nextTurn else extra7714.nextTurn
            val mergedRoute = if (extra7714.routePath.size > cm.routePath.size) extra7714.routePath else cm.routePath
            val mergedRoad = cm.roadName.ifBlank { extra7714.vehicleRoadName }
            cm = cm.copy(
                roadName = mergedRoad,
                laneGuidance = mergedLane,
                nextTurn = mergedNext,
                routePath = mergedRoute,
            )
        }

        // Priority #1: Structured k8 external-monitor `carrotNavi` always wins!
        if (cm.active && cm.source == "carrot_navi") {
            val navMerged = if (cm === frame.navi) frame else frame.copy(navi = cm)
            return applyCanFusions(navMerged)
        }

        // Priority #2: Optional Android NotificationListener fallback (when carrotNavi is absent)
        val naverFresh = enableNotificationFallback &&
            naver.active &&
            (nowMs - naver.updatedAtMs) in 0L..NAVER_FRESH_WINDOW_MS
        if (!naverFresh) {
            val navMerged = if (cm === frame.navi) frame else frame.copy(navi = cm)
            return applyCanFusions(navMerged)
        }

        val fusedCamera = selectCloserCamera(naver.camera, cm.camera)
        val fusedLimit = when {
            naver.roadLimitKph > 0 -> naver.roadLimitKph
            fusedCamera.active && fusedCamera.limitKph > 0 -> fusedCamera.limitKph
            cm.roadLimitKph > 0 -> cm.roadLimitKph
            else -> 0
        }

        val useNaverTurn = naver.turnType != "straight" || naver.distToTurnM > 0f || cm.turnType == "straight"
        val fusedTurn = if (useNaverTurn) naver.turnType else cm.turnType
        val fusedDist = if (useNaverTurn && naver.distToTurnM > 0f) naver.distToTurnM else cm.distToTurnM
        val fusedTbt = if (naver.tbtText.isNotBlank()) naver.tbtText else cm.tbtText
        val fusedRoad = if (naver.roadName.isNotBlank()) naver.roadName else cm.roadName
        val fusedEta = if (naver.etaSec > 0) naver.etaSec else cm.etaSec
        val fusedRemain = if (naver.remainDistM > 0) naver.remainDistM else cm.remainDistM
        val fusedSource = if (cm.active) "fused" else "naver"

        val fusedNavi = NaviState(
            active = true,
            source = fusedSource,
            turnType = fusedTurn,
            distToTurnM = fusedDist,
            roadName = fusedRoad,
            tbtText = fusedTbt,
            roadLimitKph = fusedLimit,
            etaSec = fusedEta,
            remainDistM = fusedRemain,
            trafficState = cm.trafficState,
            offRoute = cm.offRoute,
            camera = fusedCamera,
            curve = cm.curve,
            laneGuidance = cm.laneGuidance,
            trafficSignal = cm.trafficSignal,
            nextTurn = cm.nextTurn,
            routePath = cm.routePath,
        )
        return applyCanFusions(frame.copy(navi = fusedNavi))
    }

    internal fun selectCloserCamera(naverCam: SpeedCameraState, carrotCam: SpeedCameraState): SpeedCameraState {
        if (naverCam.active && !carrotCam.active) return naverCam
        if (!naverCam.active && carrotCam.active) return carrotCam
        if (!naverCam.active && !carrotCam.active) return SpeedCameraState()

        val nDist = if (naverCam.distM > 0f) naverCam.distM else Float.MAX_VALUE
        val cDist = if (carrotCam.distM > 0f) carrotCam.distM else Float.MAX_VALUE
        return if (nDist <= cDist) naverCam else carrotCam
    }
}
