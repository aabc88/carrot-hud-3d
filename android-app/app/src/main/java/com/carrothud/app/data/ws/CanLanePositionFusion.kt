package com.carrothud.app.data.ws

import com.carrothud.app.data.model.CanLanePositionState
import com.carrothud.app.data.model.HudTelemetryFrame
import com.carrothud.app.data.model.LaneGuidanceState
import com.carrothud.app.data.model.LaneLineData
import com.carrothud.app.data.model.ModelGeometry
import com.carrothud.app.data.model.RoadEdgeData
import kotlin.math.abs
import kotlin.math.pow

/**
 * Fuses K8 PE pure-CAN lane position signals with `modelV2` & Naver `lane_current`:
 *
 * 1. **Near-field lateral lane anchoring (`CCNC_0x1B5` `carState.stockLaneGeometry`)**:
 *    Smoothly anchors near-car 3D lane lines (`d = 0..24m`) to millimeter-accurate CAN left/right
 *    lane boundaries while preserving `modelV2`'s long-range curvature (`24..100m`).
 * 2. **Current lane index estimation (`1..count` for `추천차로 안내` & 3D route carpet)**:
 *    Fuses explicit Naver `currentLane` -> CAN `vehicleNaviJunctionLane` (`0x094/0x4B7`) ->
 *    CAN `CAM_0x362` lane boundary rules (Yellow center line = Lane 1, RoadEdge/Barrier = Edge lane,
 *    Blue bus lane offset) -> `modelV2.roadEdges` clearance geometry.
 */
object CanLanePositionFusion {

    const val RAW_CAN_FRESH_MS = 700L
    private const val NEAR_ANCHOR_RANGE_M = 24f

    fun fuse(
        frame: HudTelemetryFrame,
        rawCan: RawCanCarStateSnapshot = RawCanCarStateSnapshot(),
        nowMs: Long = System.currentTimeMillis(),
    ): HudTelemetryFrame {
        val canFresh = rawCan.updatedAtMs > 0L && (nowMs - rawCan.updatedAtMs) in 0L..RAW_CAN_FRESH_MS
        val leftCode = if (frame.ego.leftLaneLine > 0) frame.ego.leftLaneLine else if (canFresh) rawCan.leftLaneLine else 0
        val rightCode = if (frame.ego.rightLaneLine > 0) frame.ego.rightLaneLine else if (canFresh) rawCan.rightLaneLine else 0
        val junctionLane = if (canFresh && rawCan.vehicleNaviJunctionLane > 0) rawCan.vehicleNaviJunctionLane else 0

        val can1b5LeftValid = canFresh && rawCan.leftValid && rawCan.leftPositionM in -2.6f..-0.25f
        val can1b5RightValid = canFresh && rawCan.rightValid && rawCan.rightPositionM in 0.25f..2.6f
        val hasCan1b5 = can1b5LeftValid || can1b5RightValid

        // 1. Anchor 3D near-field model lanes to millimeter-accurate CAN `CCNC_0x1B5` when active
        val updatedModel = if (hasCan1b5) {
            anchorModelWithCan1b5(
                model = frame.model,
                canLeftY = if (can1b5LeftValid) -rawCan.leftPositionM else null,   // +Y = left
                canRightY = if (can1b5RightValid) -rawCan.rightPositionM else null, // -Y = right
            )
        } else {
            frame.model
        }

        // 2. Build EgoState.lanePos (prefer CAN 0x1B5; fallback to live onroad modelV2 near-car lanes)
        val lanePos = buildCanLanePositionState(
            frame = frame,
            model = updatedModel,
            canLeftValid = can1b5LeftValid,
            canRightValid = can1b5RightValid,
            rawCan = rawCan,
            junctionLane = junctionLane,
        )

        // 3. Estimate current lane index (`1..count`) for `추천차로 안내` and 3D lane highlight
        val updatedNavi = if (frame.navi.active && frame.navi.laneGuidance.present && frame.navi.laneGuidance.count >= 2) {
            val est = estimateCurrentLane(
                lg = frame.navi.laneGuidance,
                leftLaneCode = leftCode,
                rightLaneCode = rightCode,
                junctionLane = junctionLane,
                model = updatedModel,
                lanePos = lanePos,
                onroad = frame.ego.vEgoKph > 0.5f || frame.control.active || frame.control.enabled || hasCan1b5,
            )
            if (est != null && (est.first != frame.navi.laneGuidance.currentLane || est.second != frame.navi.laneGuidance.currentLaneSource)) {
                frame.navi.copy(
                    laneGuidance = frame.navi.laneGuidance.copy(
                        currentLane = est.first,
                        currentLaneSource = est.second,
                    )
                )
            } else {
                frame.navi
            }
        } else {
            frame.navi
        }

        return frame.copy(
            ego = frame.ego.copy(
                leftLaneLine = leftCode,
                rightLaneLine = rightCode,
                lanePos = lanePos,
            ),
            model = updatedModel,
            navi = updatedNavi,
        )
    }

    /**
     * Smoothly blends `model.lanes[1]` (left ego border) & `model.lanes[2]` (right ego border)
     * at near-field (`d = 0..24m`) toward K8 CAN `CCNC_0x1B5` exact positions, shifting outer lanes
     * & road edges by the shared near-field center delta so lane geometry stays cohesive.
     */
    internal fun anchorModelWithCan1b5(
        model: ModelGeometry,
        canLeftY: Float?,
        canRightY: Float?,
    ): ModelGeometry {
        val xs = model.x
        if (xs.size < 2 || model.lanes.size < 3) return model
        val l1 = model.lanes[1]
        val l2 = model.lanes[2]
        if (l1.y.size != xs.size || l2.y.size != xs.size) return model

        val modelL0 = l1.y[0]
        val modelR0 = l2.y[0]
        val deltaL = if (canLeftY != null) (canLeftY - modelL0).coerceIn(-1.4f, 1.4f) else null
        val deltaR = if (canRightY != null) (canRightY - modelR0).coerceIn(-1.4f, 1.4f) else null
        val shiftCenter = when {
            deltaL != null && deltaR != null -> (deltaL + deltaR) * 0.5f
            deltaL != null -> deltaL
            deltaR != null -> deltaR
            else -> return model
        }

        fun weight(d: Float): Float {
            val u = (1f - (d / NEAR_ANCHOR_RANGE_M)).coerceIn(0f, 1f)
            return u.pow(1.4f)
        }

        val newLanes = model.lanes.mapIndexed { idx, lane ->
            if (lane.y.size != xs.size) return@mapIndexed lane
            val shift = when (idx) {
                1 -> deltaL ?: shiftCenter
                2 -> deltaR ?: shiftCenter
                else -> shiftCenter
            }
            val newY = List(xs.size) { i -> lane.y[i] + shift * weight(xs[i]) }
            val newProb = when {
                idx == 1 && canLeftY != null -> maxOf(lane.prob, 0.92f)
                idx == 2 && canRightY != null -> maxOf(lane.prob, 0.92f)
                else -> lane.prob
            }
            LaneLineData(y = newY, prob = newProb, style = lane.style)
        }

        val newEdges = model.roadEdges.map { edge ->
            if (edge.y.size != xs.size) return@map edge
            RoadEdgeData(
                y = List(xs.size) { i -> edge.y[i] + shiftCenter * weight(xs[i]) },
                std = edge.std,
            )
        }

        return model.copy(lanes = newLanes, roadEdges = newEdges)
    }

    private fun buildCanLanePositionState(
        frame: HudTelemetryFrame,
        model: ModelGeometry,
        canLeftValid: Boolean,
        canRightValid: Boolean,
        rawCan: RawCanCarStateSnapshot,
        junctionLane: Int,
    ): CanLanePositionState {
        if (canLeftValid || canRightValid) {
            val lDist = if (canLeftValid) (-rawCan.leftPositionM).coerceIn(0.2f, 3.0f) else 0f
            val rDist = if (canRightValid) rawCan.rightPositionM.coerceIn(0.2f, 3.0f) else 0f
            val width = when {
                canLeftValid && canRightValid -> (lDist + rDist).coerceIn(2.2f, 4.8f)
                else -> 3.4f
            }
            // +right / -left offset from lane center
            val offsetM = when {
                canLeftValid && canRightValid -> ((lDist - rDist) * 0.5f).coerceIn(-1.5f, 1.5f)
                canLeftValid -> (lDist - width * 0.5f).coerceIn(-1.5f, 1.5f)
                else -> (width * 0.5f - rDist).coerceIn(-1.5f, 1.5f)
            }
            return CanLanePositionState(
                active = true,
                leftValid = canLeftValid,
                rightValid = canRightValid,
                leftDistM = lDist,
                rightDistM = rDist,
                laneWidthM = width,
                lateralOffsetM = offsetM,
                leftQuality = rawCan.leftQuality,
                rightQuality = rawCan.rightQuality,
                junctionLane = junctionLane,
                source = "can_1b5",
            )
        }

        // Fallback onroad: measure near-car lateral offset from modelV2.laneLines[1,2]
        val isDriving = frame.ego.vEgoKph > 0.5f || frame.control.active || frame.control.enabled
        val l1 = model.lanes.getOrNull(1)
        val l2 = model.lanes.getOrNull(2)
        if (isDriving && l1 != null && l2 != null && l1.y.isNotEmpty() && l2.y.isNotEmpty()) {
            val lOk = l1.prob >= 0.30f && l1.y[0] in 0.25f..3.2f
            val rOk = l2.prob >= 0.30f && l2.y[0] in -3.2f..-0.25f
            if (lOk || rOk) {
                val lDist = if (lOk) l1.y[0] else 0f
                val rDist = if (rOk) -l2.y[0] else 0f
                val width = if (lOk && rOk) (lDist + rDist).coerceIn(2.4f, 4.6f) else 3.4f
                val offsetM = when {
                    lOk && rOk -> ((lDist - rDist) * 0.5f).coerceIn(-1.5f, 1.5f)
                    lOk -> (lDist - width * 0.5f).coerceIn(-1.5f, 1.5f)
                    else -> (width * 0.5f - rDist).coerceIn(-1.5f, 1.5f)
                }
                return CanLanePositionState(
                    active = true,
                    leftValid = lOk,
                    rightValid = rOk,
                    leftDistM = lDist,
                    rightDistM = rDist,
                    laneWidthM = width,
                    lateralOffsetM = offsetM,
                    junctionLane = junctionLane,
                    source = "model",
                )
            }
        }

        return CanLanePositionState(junctionLane = junctionLane)
    }

    /**
     * Estimates 1-indexed current lane (`1..lg.count`) + confidence source (`"navi"`, `"can"`, `"vision"`).
     */
    internal fun estimateCurrentLane(
        lg: LaneGuidanceState,
        leftLaneCode: Int,
        rightLaneCode: Int,
        junctionLane: Int,
        model: ModelGeometry,
        lanePos: CanLanePositionState,
        onroad: Boolean,
    ): Pair<Int, String>? {
        val count = lg.count
        if (count < 2) return null

        // Priority 1: Explicit Naver/TMAP `currentLane`
        if (lg.currentLane in 1..count && lg.currentLaneSource.let { it.isEmpty() || it == "navi" }) {
            return lg.currentLane to "navi"
        }

        // Priority 2: CAN OEM Navi `vehicleNaviJunctionLane` (0x094/0x4B7)
        if (junctionLane in 1..count) {
            return junctionLane to "can"
        }

        // Priority 3: Hard CAN `CAM_0x362` lane color & boundary classification!
        val leftColor = leftLaneCode / 10   // 1=white, 2=yellow, 3=blue
        val leftType = leftLaneCode % 10    // 0=dashed, 1=solid, 3=road edge, 8=barrier
        val rightColor = rightLaneCode / 10
        val rightType = rightLaneCode % 10

        val leftIsYellow = leftColor == 2
        val leftIsBarrier = leftLaneCode > 0 && (leftType == 3 || leftType == 8)
        val rightIsBarrier = rightLaneCode > 0 && (rightType == 3 || rightType == 8)

        if (leftIsYellow || leftIsBarrier) {
            return 1 to "can"
        }
        if (rightIsBarrier) {
            return count to "can"
        }
        if (leftColor == 3 && count >= 3) {
            // Left is central bus-only blue lane -> ego is in Lane 2
            return 2 to "can"
        }
        if (rightColor == 3 && count >= 2) {
            // Right is curb-side bus-only blue lane -> ego is in (count - 1)
            return (count - 1).coerceAtLeast(1) to "can"
        }

        // Priority 4: Onroad `modelV2.roadEdges` + `laneLines` geometric lane counting
        if (!onroad) return null
        val l1 = model.lanes.getOrNull(1)
        val l2 = model.lanes.getOrNull(2)
        val leftEdge = model.roadEdges.getOrNull(0)
        val rightEdge = model.roadEdges.getOrNull(1)
        if (l1 == null || l2 == null || leftEdge == null || rightEdge == null) return null
        if (l1.y.isEmpty() || l2.y.isEmpty() || leftEdge.y.isEmpty() || rightEdge.y.isEmpty()) return null

        val laneW = if (lanePos.laneWidthM in 2.5f..4.4f) {
            lanePos.laneWidthM
        } else {
            (l1.y[0] - l2.y[0]).coerceIn(2.7f, 4.2f)
        }
        val leftSpace = (leftEdge.y[0] - l1.y[0]).coerceAtLeast(0f)
        val rightSpace = (l2.y[0] - rightEdge.y[0]).coerceAtLeast(0f)

        // Solid white right line + tight right road edge -> rightmost lane (CAN + Vision lock!)
        if (rightColor == 1 && rightType == 1 && rightSpace < 1.85f && rightEdge.std < 1.2f) {
            return count to "can"
        }
        // Solid white left line + tight left road edge -> leftmost lane (highway guardrail)
        if (leftColor == 1 && leftType == 1 && leftSpace < 1.85f && leftEdge.std < 1.2f) {
            return 1 to "can"
        }

        val leftReliable = leftEdge.std < 1.0f && leftSpace < count * laneW + 2.5f
        val rightReliable = rightEdge.std < 1.0f && rightSpace < count * laneW + 2.5f
        if (!leftReliable && !rightReliable) return null

        val estLeft = ((leftSpace + 0.85f) / laneW).toInt().coerceIn(0, count - 1)
        val estRight = ((rightSpace + 0.85f) / laneW).toInt().coerceIn(0, count - 1)

        val estLane = when {
            leftReliable && rightReliable -> {
                val fromLeft = (estLeft + 1).coerceIn(1, count)
                val fromRight = (count - estRight).coerceIn(1, count)
                if (abs(fromLeft - fromRight) <= 1) {
                    if (rightEdge.std < leftEdge.std) fromRight else fromLeft
                } else {
                    // Pick the closer edge (more accurately observed by front camera)
                    if (rightSpace <= leftSpace) fromRight else fromLeft
                }
            }
            rightReliable -> (count - estRight).coerceIn(1, count)
            else -> (estLeft + 1).coerceIn(1, count)
        }
        return estLane to "vision"
    }
}
