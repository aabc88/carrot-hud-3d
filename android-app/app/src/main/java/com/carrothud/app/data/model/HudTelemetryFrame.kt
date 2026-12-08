package com.carrothud.app.data.model

import kotlinx.serialization.Serializable

@Serializable
data class HudTelemetryFrame(
    val v: Int = 1,
    val seq: Int = 0,
    val tsMs: Long = 0L,
    val source: String = "mock",
    val ego: EgoState = EgoState(),
    val control: ControlState = ControlState(),
    val noa: NoaState = NoaState(),
    val model: ModelGeometry = ModelGeometry(),
    val objects: List<TrackedObject> = emptyList(),
    val navi: NaviState = NaviState(),
)

@Serializable
data class CanLanePositionState(
    val active: Boolean = false,
    val leftValid: Boolean = false,
    val rightValid: Boolean = false,
    val leftDistM: Float = 0f,       // distance to left lane line (meters, > 0)
    val rightDistM: Float = 0f,      // distance to right lane line (meters, > 0)
    val laneWidthM: Float = 0f,      // measured lane width when both sides valid
    val lateralOffsetM: Float = 0f,  // +right / -left offset from lane center (meters)
    val leftQuality: Int = 0,
    val rightQuality: Int = 0,
    val junctionLane: Int = 0,       // 1-indexed CAN vehicleNaviJunctionLane (0x094/0x4B7)
    val source: String = "none",     // "can_1b5" | "model" | "none"
)

@Serializable
data class EgoState(
    val vEgoMs: Float = 0f,
    val vEgoKph: Float = 0f,
    val vCruiseKph: Float = 0f,
    val steerAngleDeg: Float = 0f,
    val aEgoMs2: Float = 0f,
    val gasPressed: Boolean = false,
    val brakePressed: Boolean = false,
    val gear: String = "D",
    val leftBlinker: Boolean = false,
    val rightBlinker: Boolean = false,
    val leftBlindspot: Boolean = false,
    val rightBlindspot: Boolean = false,
    val leftLaneLine: Int = 0,
    val rightLaneLine: Int = 0,
    val gapLevel: Int = 2,
    val lanePos: CanLanePositionState = CanLanePositionState(),
)

@Serializable
data class ControlState(
    val enabled: Boolean = false,
    val active: Boolean = false,
    val latActive: Boolean = false,
    val longActive: Boolean = false,
    val experimentalMode: Boolean = false,
    val state: String = "disabled",
    val laneChangeState: String = "off",
    val laneChangeDir: String = "none",
    val desire: String = "none",
    val lead2PreDecel: Boolean = false,
)

@Serializable
data class NoaState(
    val active: Boolean = false,
    val mode: String = "OFF",
    val state: String = "IDLE",
    val dryRun: Boolean = false,
    val badgeText: String = "",
    val statusText: String = "",
    val vTargetKph: Float = 0f,
    val speedLimitActive: Boolean = false,
    val alertText1: String = "",
    val alertText2: String = "",
    val severity: String = "normal",
)

@Serializable
data class ModelGeometry(
    val x: List<Float> = emptyList(),
    val pathY: List<Float> = emptyList(),
    val lanes: List<LaneLineData> = emptyList(),
    val roadEdges: List<RoadEdgeData> = emptyList(),
)

@Serializable
data class LaneLineData(
    val y: List<Float> = emptyList(),
    val prob: Float = 0f,
    val style: String = "unknown",
)

@Serializable
data class RoadEdgeData(
    val y: List<Float> = emptyList(),
    val std: Float = 1f,
)

@Serializable
data class TrackedObject(
    val id: Int = 0,
    val role: String = "track",
    val kind: String = "car",
    val source: String = "frontRadar",
    val dRel: Float = 0f,
    val yRel: Float = 0f,
    val vRel: Float = 0f,
    val yvRel: Float = 0f,
    val vAbsKph: Float = 0f,
    val aRel: Float = 0f,
    val prob: Float = 1f,
)

@Serializable
data class RoutePoint2D(
    val x: Float = 0f, // +X forward (meters)
    val y: Float = 0f, // +Y left (meters)
)

@Serializable
data class NextTurnState(
    val present: Boolean = false,
    val turnType: String = "straight",
    val distM: Float = 0f,
    val text: String = "",
)

@Serializable
data class NaviState(
    val active: Boolean = false,
    val source: String = "none", // carrot_navi | fused | carrotman | naver | none
    val turnType: String = "none",
    val distToTurnM: Float = 0f,
    val roadName: String = "",
    val tbtText: String = "",
    val roadLimitKph: Int = 0,
    val etaSec: Int = 0,
    val remainDistM: Int = 0,
    val trafficState: Int = 0,
    val offRoute: Boolean = false,
    val camera: SpeedCameraState = SpeedCameraState(),
    val curve: CurveState = CurveState(),
    val laneGuidance: LaneGuidanceState = LaneGuidanceState(),
    val trafficSignal: TrafficSignalState = TrafficSignalState(),
    val nextTurn: NextTurnState = NextTurnState(),
    val routePath: List<RoutePoint2D> = emptyList(),
)

@Serializable
data class LaneGuidanceState(
    val present: Boolean = false,
    val count: Int = 0,
    val currentLane: Int = -1,
    val currentLaneSource: String = "",            // "navi" | "can" | "vision" | ""
    val available: List<Int> = emptyList(),        // raw per-lane bitmask or recommended list
    val turnInfo: List<Int> = emptyList(),         // per-lane TMAP/Naver direction bits: 0x01 U, 0x02 L, 0x04 SL, 0x08 S, 0x10 SR, 0x20 R
    val recommendedLanes: List<Int> = emptyList(), // 1-indexed recommended lanes resolved from available/etcInfo/turnInfo
    val distanceM: Int = 0,
)

@Serializable
data class TrafficSignalState(
    val visible: Boolean = false,
    val distanceM: Int = 0,
    val redOn: Boolean = false,
    val redRemainSec: Int = 0,
    val greenOn: Boolean = false,
    val greenRemainSec: Int = 0,
)

@Serializable
data class SpeedCameraState(
    val active: Boolean = false,
    val type: String = "none",
    val limitKph: Int = 0,
    val distM: Float = 0f,
    val label: String = "",
    val sectionAvgKph: Float = 0f,
    val sectionProgress: Float = 0f,
)

@Serializable
data class CurveState(
    val active: Boolean = false,
    val speedKph: Float = 0f,
    val isRamp: Boolean = false,
)
