package com.carrothud.app.data.ws

import com.carrothud.app.data.model.ControlState
import com.carrothud.app.data.model.CurveState
import com.carrothud.app.data.model.EgoState
import com.carrothud.app.data.model.HudTelemetryFrame
import com.carrothud.app.data.model.LaneGuidanceState
import com.carrothud.app.data.model.LaneLineData
import com.carrothud.app.data.model.ModelGeometry
import com.carrothud.app.data.model.NaviState
import com.carrothud.app.data.model.NextTurnState
import com.carrothud.app.data.model.NoaState
import com.carrothud.app.data.model.RoadEdgeData
import com.carrothud.app.data.model.RoutePoint2D
import com.carrothud.app.data.model.SpeedCameraState
import com.carrothud.app.data.model.TrackedObject
import com.carrothud.app.data.model.TrafficSignalState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Native Kotlin little-endian binary decoder for CarrotPilot `k8` port 7000
 * `/ws/compact_state` (`CVS1` single frame & `CVB1` batch frame).
 *
 * Matches `openpilot/selfdrive/carrot/realtime/compact_state.py` byte-for-byte,
 * letting the Android HUD app connect DIRECTLY to Comma 4 port 7000 with ZERO
 * extra bridge scripts and ZERO extra CPU load on the Comma device.
 */
class CompactStateDecoder {

    private var seqCounter = 0

    // Latest decoded service caches
    private var carState: DecodedCarState? = null
    private var selfdriveState: DecodedSelfdriveState? = null
    private var carControl: DecodedCarControl? = null
    private var lateralPlan: DecodedLateralPlan? = null
    private var modelV2: DecodedModelV2? = null
    private var radarState: DecodedRadarState? = null
    private var liveTracks: List<DecodedRadarPoint> = emptyList()
    private var carrotMan: DecodedCarrotMan? = null
    private var carrotNavi: DecodedCarrotNavi? = null

    private data class RawTrackMemory(
        var validCount: Int = 0,
        var movingCount: Int = 0,
        var everConfirmedMoving: Boolean = false,
        var lastSeenMs: Long = 0L,
    )

    private val rawTrackHistory = HashMap<Int, RawTrackMemory>()

    /**
     * Decodes a raw WebSocket binary message (`CVS1` or `CVB1`) and returns a fresh
     * [HudTelemetryFrame] if at least one known service frame was decoded.
     */
    @Synchronized
    fun consumePacket(bytes: ByteArray, nowMs: Long = System.currentTimeMillis()): HudTelemetryFrame? {
        if (bytes.size < 6) return null
        val updated = when {
            isMagic(bytes, 0, MAGIC_CVB1) -> consumeBatch(bytes)
            isMagic(bytes, 0, MAGIC_CVS1) -> consumeSingleFrame(bytes, 0, bytes.size)
            else -> false
        }
        if (!updated) return null
        return buildTelemetryFrame(nowMs)
    }

    private fun consumeBatch(bytes: ByteArray): Boolean {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(4)
        if (bb.remaining() < 2) return false
        val count = bb.short.toInt() and 0xFFFF
        var any = false
        for (i in 0 until count) {
            if (bb.remaining() < 4) break
            val frameLen = bb.int
            if (frameLen < 8 || frameLen > bb.remaining()) break
            val start = bb.position()
            if (consumeSingleFrame(bytes, start, frameLen)) any = true
            bb.position(start + frameLen)
        }
        return any
    }

    private fun consumeSingleFrame(bytes: ByteArray, offset: Int, length: Int): Boolean {
        if (length < 8 || !isMagic(bytes, offset, MAGIC_CVS1)) return false
        val serviceId = bytes[offset + 4].toInt() and 0xFF
        val reader = SafeLeReader(bytes, offset + 8, offset + length)
        when (serviceId) {
            SID_CAR_STATE -> carState = decodeCarState(reader)
            SID_CARROT_MAN -> carrotMan = decodeCarrotMan(reader)
            SID_SELFDRIVE_STATE -> selfdriveState = decodeSelfdriveState(reader)
            SID_MODEL_V2 -> modelV2 = decodeModelV2(reader)
            SID_LATERAL_PLAN -> lateralPlan = decodeLateralPlan(reader)
            SID_RADAR_STATE -> radarState = decodeRadarState(reader)
            SID_CAR_CONTROL -> carControl = decodeCarControl(reader)
            SID_LIVE_TRACKS -> liveTracks = decodeLiveTracks(reader)
            SID_CARROT_NAVI -> carrotNavi = decodeCarrotNavi(reader)
            else -> return false
        }
        return true
    }

    // ── Individual compact_state.py decoders (exact field order) ──

    private fun decodeCarState(r: SafeLeReader): DecodedCarState {
        val vEgo = r.f32()
        val aEgo = r.f32()
        val vEgoCluster = r.f32()
        val vCruiseCluster = r.f32()
        val steerDeg = r.f32()
        val brakeHold = r.bool()
        val softHold = r.i16()
        val carrotCruise = r.i16()
        val gearStep = r.i16()
        val useLaneLineSpeed = r.f32()
        val brakeLights = r.bool()
        val leftBlindspot = r.bool()
        val rightBlindspot = r.bool()
        val leftLaneLine = r.i16()
        val rightLaneLine = r.i16()
        val gearIdx = r.u8()
        val leftBlinker = r.bool()
        val rightBlinker = r.bool()
        // Skip trailing display-only fields (fuelGauge, ureaGauge, tpms[4], evModeValid, evModeActive)
        return DecodedCarState(
            vEgoMs = vEgo,
            aEgoMs2 = aEgo,
            vEgoClusterMs = vEgoCluster,
            vCruiseCluster = vCruiseCluster,
            steerAngleDeg = steerDeg,
            brakePressed = brakeLights || brakeHold,
            leftBlindspot = leftBlindspot,
            rightBlindspot = rightBlindspot,
            leftLaneLine = leftLaneLine,
            rightLaneLine = rightLaneLine,
            gear = GEAR_ENUM.getOrElse(gearIdx) { "D" },
            leftBlinker = leftBlinker,
            rightBlinker = rightBlinker,
            carrotCruise = carrotCruise,
        )
    }

    private fun decodeCarrotMan(r: SafeLeReader): DecodedCarrotMan {
        val activeCarrot = r.i32()
        val nRoadLimitSpeed = r.i32()
        val xSpdType = r.i32()
        val xSpdLimit = r.i32()
        val xSpdDist = r.i32()
        r.i32() // xSpdCountDown
        val xTurnInfo = r.i32()
        val xDistToTurn = r.i32()
        r.i32() // xTurnCountDown
        val atcType = r.text()
        val szPosRoadName = r.text()
        val szTBTMainText = r.text()
        val desiredSpeed = r.i32()
        r.f32(); r.f32(); r.f32(); r.f32() // xPosLat, xPosLon, xPosAngle, xPosSpeed
        val trafficState = r.i32()
        val nGoPosDist = r.i32()
        val nGoPosTime = r.i32()
        val szSdiDescr = r.text()
        r.text() // naviPaths
        val desiredSource = r.text()
        val vehicleNaviActive = r.bool()
        val vehicleNaviSpeed = r.i32()
        val vehicleNaviSectionActive = r.bool()
        val vehicleNaviAvailable = r.bool()
        val vehicleNaviCurveCurrentSpeed = r.f32()
        val vehicleNaviCurveIsRamp = r.bool()
        val vehicleNaviJunctionType = r.u8()
        val vehicleNaviJunctionSide = r.u8()
        val vehicleNaviJunctionDistance = r.i32()
        return DecodedCarrotMan(
            activeCarrot = activeCarrot,
            roadLimitSpeed = nRoadLimitSpeed,
            xSpdType = xSpdType,
            xSpdLimit = xSpdLimit,
            xSpdDist = xSpdDist,
            xTurnInfo = xTurnInfo,
            xDistToTurn = xDistToTurn,
            atcType = atcType,
            roadName = szPosRoadName,
            tbtMainText = szTBTMainText,
            desiredSpeed = desiredSpeed,
            trafficState = trafficState,
            goPosDistM = nGoPosDist,
            goPosTimeSec = nGoPosTime,
            sdiDescr = szSdiDescr,
            desiredSource = desiredSource,
            vehicleNaviActive = vehicleNaviActive,
            vehicleNaviSpeed = vehicleNaviSpeed,
            vehicleNaviSectionActive = vehicleNaviSectionActive,
            vehicleNaviCurveSpeed = vehicleNaviCurveCurrentSpeed,
            vehicleNaviCurveIsRamp = vehicleNaviCurveIsRamp,
            vehicleNaviJunctionType = vehicleNaviJunctionType,
            vehicleNaviJunctionSide = vehicleNaviJunctionSide,
            vehicleNaviJunctionDistance = vehicleNaviJunctionDistance,
        )
    }

    private fun decodeSelfdriveState(r: SafeLeReader): DecodedSelfdriveState {
        val enabled = r.bool()
        val personalityIdx = r.u8()
        val alertStatusIdx = r.u8()
        r.u8() // alertSize
        r.text() // alertType
        val alertText1 = r.text()
        val alertText2 = r.text()
        return DecodedSelfdriveState(
            enabled = enabled,
            personalityIdx = personalityIdx,
            alertStatus = ALERT_STATUS_ENUM.getOrElse(alertStatusIdx) { "normal" },
            alertText1 = alertText1,
            alertText2 = alertText2,
        )
    }

    private fun decodeCarControl(r: SafeLeReader): DecodedCarControl {
        val latActive = r.bool()
        val longActive = r.bool()
        val steerAct = r.f32()
        val accelAct = r.f32()
        val curvAct = r.f32()
        return DecodedCarControl(latActive, longActive, steerAct, accelAct, curvAct)
    }

    private fun decodeLateralPlan(r: SafeLeReader): DecodedLateralPlan {
        r.bool() // useLaneLines
        r.text() // latDebugText
        r.skipXyz() // position
        r.skipF32List() // distances
        val lcStateIdx = r.u8()
        val lcDirIdx = r.u8()
        return DecodedLateralPlan(
            laneChangeState = LC_STATE_ENUM.getOrElse(lcStateIdx) { "off" },
            laneChangeDir = LC_DIR_ENUM.getOrElse(lcDirIdx) { "none" },
        )
    }

    private fun decodeModelV2(r: SafeLeReader): DecodedModelV2 {
        r.u32() // frameId
        r.u32() // frameIdExtra
        val pos = r.xyz()
        r.skipI16CmList() // velocity.x
        val laneCount = r.u8()
        val laneXyz = List(laneCount) { r.xyz() }
        val laneProbs = r.f32List()
        val edgeCount = r.u8()
        val edgeXyz = List(edgeCount) { r.xyz() }
        val edgeStds = r.f32List()
        // Remaining fields (leadsV3, laneLineStds, frameAge, ...) not needed for 3D geometry
        return DecodedModelV2(pos, laneXyz, laneProbs, edgeXyz, edgeStds)
    }

    private fun decodeRadarLead(r: SafeLeReader): DecodedRadarLead {
        val dRel = r.f32()
        val yRel = r.f32()
        val vRel = r.f32()
        val aRel = r.f32()
        val vLead = r.f32()
        r.f32(); r.f32() // aLead, dPath
        val vLat = r.f32()
        r.f32(); r.f32() // vLeadK, aLeadK
        val fcw = r.bool()
        val status = r.bool()
        r.f32() // aLeadTau
        val modelProb = r.f32()
        val radar = r.bool()
        val radarTrackId = r.i32()
        r.f32(); r.f32() // jLead, score
        return DecodedRadarLead(dRel, yRel, vRel, aRel, vLead, vLat, fcw, status, modelProb, radar, radarTrackId)
    }

    private fun decodeRadarState(r: SafeLeReader): DecodedRadarState {
        val leadOne = decodeRadarLead(r)
        val leadTwo = decodeRadarLead(r)
        val leadRight = decodeRadarLead(r)
        val leadLeft = decodeRadarLead(r)
        val leadsLeft = List(r.u8()) { decodeRadarLead(r) }
        val leadsCenter = List(r.u8()) { decodeRadarLead(r) }
        val leadsRight = List(r.u8()) { decodeRadarLead(r) }
        return DecodedRadarState(leadOne, leadTwo, leadRight, leadLeft, leadsLeft, leadsCenter, leadsRight)
    }

    private fun decodeLiveTracks(r: SafeLeReader): List<DecodedRadarPoint> {
        val count = r.u8()
        return List(count) {
            val trackId = r.u32().toInt()
            val dRel = r.f32()
            val yRel = r.f32()
            val vRel = r.f32()
            val measured = r.bool()
            val srcIdx = r.u8()
            DecodedRadarPoint(
                trackId = trackId,
                dRel = dRel,
                yRel = yRel,
                vRel = vRel,
                measured = measured,
                source = RADAR_SRC_ENUM.getOrElse(srcIdx) { "frontRadar" },
            )
        }
    }

    private fun decodeNaviGuidance(r: SafeLeReader): DecodedNaviGuidance {
        val present = r.bool()
        val distM = r.i32()
        val timeSec = r.i32()
        val turnType = r.i32()
        val roadName = r.text()
        val mainText = r.text()
        val pointValid = r.bool()
        r.f64(); r.f64() // lat, lon
        return DecodedNaviGuidance(present, distM, timeSec, turnType, roadName, mainText, pointValid)
    }

    private fun decodeNaviLane(r: SafeLeReader): DecodedNaviLane {
        val present = r.bool()
        val count = r.i16()
        val distM = r.i32()
        val visible = r.bool()
        val available = r.i16List()
        return DecodedNaviLane(present, count, distM, visible, available)
    }

    private fun decodeCarrotNavi(r: SafeLeReader): DecodedCarrotNavi {
        r.u16() // schemaVersion
        r.u64() // generation
        r.text() // sessionId
        r.u64() // publishMonoTimeNanos
        val connected = r.bool()

        // vehicle
        val vehPresent = r.bool()
        val vehLat = r.f64()
        val vehLon = r.f64()
        val vehHeadingDeg = r.f32()
        r.f32() // speedKph
        val vehRoadName = r.text()

        val gCur = decodeNaviGuidance(r)
        val gNext = decodeNaviGuidance(r)
        val laneCur = decodeNaviLane(r)
        val aheadCnt = r.u8()
        for (i in 0 until aheadCnt) decodeNaviLane(r)

        // speed (28 fields)
        val roadLimitValid = r.bool()
        val roadLimitKph = r.i16()
        val sdiPresent = r.bool()
        val sdiType = r.i32()
        val sdiDistM = r.i32()
        val sdiSpeedKph = r.i16()
        r.i32(); r.i32(); r.i16(); r.i32() // sdiSectionType, sdiBlockType, sdiBlockSpeedKph, sdiBlockDistanceM
        val secSdiPresent = r.bool()
        val secSdiType = r.i32()
        val secSdiDistM = r.i32()
        val secSdiSpeedKph = r.i16()
        r.i32(); r.i32(); r.i16(); r.i32()
        val sectionPresent = r.bool()
        val sectionActive = r.bool()
        val sectionSpeedLimitKph = r.i16()
        val sectionAverageKph = r.f32()
        r.f32() // sectionOverallAverageKph
        val sectionRemainDistM = r.f32()
        r.i32() // sectionRemainTime
        val sectionProgress = r.f32()
        r.bool(); r.bool() // suspended, offRoute

        // trafficSignal (19 fields)
        val sigVisible = r.bool()
        val sigDistM = r.i32()
        val redValid = r.bool(); val redOn = r.bool(); val redRemainSec = r.i16()
        r.bool(); r.bool(); r.i16() // left
        val greenValid = r.bool(); val greenOn = r.bool(); val greenRemainSec = r.i16()
        r.bool(); r.bool(); r.i16() // right
        r.bool(); r.bool(); r.i16() // uturn
        r.bool(); r.i16() // uiCounter

        // crossroad (3 fields)
        r.bool(); r.i32(); r.i32()

        // route (6 fields — decode full 64-pt GPS polyline!)
        val routePresent = r.bool()
        val remainDistM = r.i32()
        val remainTimeSec = r.i32()
        r.i32(); r.i32() // moved, total
        val polylineCoords = r.coordList()

        // navigationStatus (3 fields)
        val guidanceActive = r.bool()
        val offRoute = r.bool()
        val statusRoutePresent = r.bool()

        val projectedRoute = if (vehPresent && polylineCoords.size >= 2) {
            CarrotNavi7714Poller.projectPolylineToVehicleFrame(
                lat0 = vehLat,
                lon0 = vehLon,
                headingDeg = vehHeadingDeg.toDouble(),
                coords = polylineCoords,
            )
        } else {
            emptyList()
        }

        return DecodedCarrotNavi(
            connected = connected,
            vehicleRoadName = if (vehPresent) vehRoadName else "",
            guidanceCurrent = gCur,
            guidanceNext = gNext,
            laneCurrent = laneCur,
            roadLimitKph = if (roadLimitValid && roadLimitKph > 0) roadLimitKph else 0,
            sdiPresent = sdiPresent,
            sdiType = sdiType,
            sdiDistM = sdiDistM,
            sdiSpeedKph = sdiSpeedKph,
            secSdiPresent = secSdiPresent,
            secSdiDistM = secSdiDistM,
            secSdiSpeedKph = secSdiSpeedKph,
            sectionActive = sectionPresent && sectionActive,
            sectionSpeedLimitKph = sectionSpeedLimitKph,
            sectionAverageKph = sectionAverageKph,
            sectionRemainDistM = sectionRemainDistM,
            sectionProgress = sectionProgress.coerceIn(0f, 1f),
            signalVisible = sigVisible,
            signalDistM = sigDistM,
            redOn = redValid && redOn,
            redRemainSec = redRemainSec.coerceAtLeast(0),
            greenOn = greenValid && greenOn,
            greenRemainSec = greenRemainSec.coerceAtLeast(0),
            routePresent = routePresent || statusRoutePresent,
            remainDistM = remainDistM.coerceAtLeast(0),
            remainTimeSec = remainTimeSec.coerceAtLeast(0),
            guidanceActive = guidanceActive,
            offRoute = offRoute,
            routePath = projectedRoute,
        )
    }

    // ── Assemble unified HudTelemetryFrame from cached compact services ──

    private fun buildTelemetryFrame(nowMs: Long): HudTelemetryFrame {
        val cs = carState
        val ss = selfdriveState
        val cc = carControl
        val lp = lateralPlan
        val mv = modelV2
        val rs = radarState
        val cm = carrotMan
        val cn = carrotNavi

        val vEgoMs = cs?.vEgoMs ?: 0f
        val vEgoKph = if (cs != null && cs.vEgoClusterMs > 0.1f) cs.vEgoClusterMs * 3.6f else vEgoMs * 3.6f
        val vCruiseKph = when {
            cs != null && cs.vCruiseCluster in 1f..249f -> cs.vCruiseCluster
            cm != null && cm.desiredSpeed in 1..249 -> cm.desiredSpeed.toFloat()
            else -> 0f
        }
        val leftLaneCode = cs?.leftLaneLine ?: 0
        val rightLaneCode = cs?.rightLaneLine ?: 0

        val ego = EgoState(
            vEgoMs = vEgoMs,
            vEgoKph = vEgoKph,
            vCruiseKph = vCruiseKph,
            steerAngleDeg = cs?.steerAngleDeg ?: 0f,
            aEgoMs2 = cs?.aEgoMs2 ?: 0f,
            brakePressed = cs?.brakePressed ?: false,
            gear = cs?.gear ?: "D",
            leftBlinker = cs?.leftBlinker ?: false,
            rightBlinker = cs?.rightBlinker ?: false,
            leftBlindspot = cs?.leftBlindspot ?: false,
            rightBlindspot = cs?.rightBlindspot ?: false,
            leftLaneLine = leftLaneCode,
            rightLaneLine = rightLaneCode,
            gapLevel = 2,
        )

        val enabled = ss?.enabled ?: false
        val latActive = cc?.latActive ?: enabled
        val longActive = cc?.longActive ?: enabled
        val control = ControlState(
            enabled = enabled,
            active = enabled || latActive,
            latActive = latActive,
            longActive = longActive,
            state = if (enabled) "enabled" else "disabled",
            laneChangeState = lp?.laneChangeState ?: "off",
            laneChangeDir = lp?.laneChangeDir ?: "none",
            desire = if ((lp?.laneChangeDir ?: "none") != "none") "laneChange${lp?.laneChangeDir}" else "none",
        )

        val navi = buildNaviState(cn, cm)

        val noaAlert1 = ss?.alertText1?.ifBlank { "" } ?: ""
        val noaAlert2 = ss?.alertText2?.ifBlank { "" } ?: ""
        val noa = NoaState(
            active = enabled || latActive,
            mode = if (navi.active && navi.roadLimitKph >= 80) "HIGHWAY_NOA" else if (enabled) "CITY_NOD" else "OFF",
            state = if (navi.turnType.startsWith("exit_") && navi.distToTurnM in 1f..550f) "EXIT_APPROACH" else if (enabled) "CRUISE_KEEP" else "IDLE",
            badgeText = if (enabled) "CARROT NOA" else if (latActive) "CARROT LAT" else "STANDBY",
            statusText = cm?.desiredSource ?: "",
            vTargetKph = vCruiseKph,
            speedLimitActive = navi.camera.active,
            alertText1 = noaAlert1,
            alertText2 = noaAlert2,
            severity = ss?.alertStatus ?: "normal",
        )

        val model = buildModelGeometry(mv, leftLaneCode, rightLaneCode, navi.routePath)
        val objects = buildTrackedObjects(
            vEgoMs = vEgoMs,
            rs = rs,
            points = liveTracks,
            model = model,
            leftLaneCode = leftLaneCode,
            rightLaneCode = rightLaneCode,
            nowMs = nowMs,
        )

        return HudTelemetryFrame(
            v = 1,
            seq = ++seqCounter,
            tsMs = nowMs,
            source = "k8_7000",
            ego = ego,
            control = control,
            noa = noa,
            model = model,
            objects = objects,
            navi = navi,
        )
    }

    private fun buildModelGeometry(
        mv: DecodedModelV2?,
        leftCode: Int,
        rightCode: Int,
        routePath: List<RoutePoint2D> = emptyList(),
    ): ModelGeometry {
        if (mv == null || mv.position.x.isEmpty()) {
            // Offroad / parked preview road: smoothly curves along real Naver GPS routePath when available!
            val centerY = if (routePath.size >= 2) {
                val rawArr = FloatArray(SAMPLE_X.size) { i ->
                    val x = SAMPLE_X[i]
                    val raw = sampleRouteY(routePath, x)
                    val blend = (x / 22f).coerceIn(0f, 1f)
                    (raw * blend).coerceIn(-24f, 24f)
                }
                // 3-pass smoothing so sparse GPS vertices form a silky-smooth 3D road curve
                repeat(3) {
                    val tmp = rawArr.copyOf()
                    for (i in 1 until rawArr.size - 1) {
                        rawArr[i] = tmp[i - 1] * 0.25f + tmp[i] * 0.50f + tmp[i + 1] * 0.25f
                    }
                }
                rawArr.toList()
            } else {
                List(SAMPLE_X.size) { 0f }
            }
            return ModelGeometry(
                x = SAMPLE_X,
                pathY = centerY,
                lanes = listOf(
                    LaneLineData(centerY.map { it + 5.25f }, 0.65f, "solid"),
                    LaneLineData(centerY.map { it + 1.75f }, 0.90f, "dashed"),
                    LaneLineData(centerY.map { it - 1.75f }, 0.90f, "dashed"),
                    LaneLineData(centerY.map { it - 5.25f }, 0.65f, "solid"),
                ),
                roadEdges = listOf(
                    RoadEdgeData(centerY.map { it + 5.8f }, 0.3f),
                    RoadEdgeData(centerY.map { it - 5.8f }, 0.3f),
                ),
            )
        }
        val pathY = resampleFlipY(mv.position.x, mv.position.y)
        val defaults = listOf("solid", "dashed", "dashed", "solid")
        val lanes = (0 until 4).map { idx ->
            val xyz = mv.laneLines.getOrNull(idx)
            val prob = mv.laneLineProbs.getOrElse(idx) { 0f }.coerceIn(0f, 1f)
            val ys = if (xyz != null && xyz.x.isNotEmpty()) resampleFlipY(xyz.x, xyz.y) else List(SAMPLE_X.size) { 0f }
            val style = when (idx) {
                1 -> laneStyleFromCode(leftCode, "dashed")
                2 -> laneStyleFromCode(rightCode, "dashed")
                else -> defaults[idx]
            }
            LaneLineData(y = ys, prob = prob, style = style)
        }
        val edges = (0 until 2).map { idx ->
            val xyz = mv.roadEdges.getOrNull(idx)
            val std = mv.roadEdgeStds.getOrElse(idx) { 1f }
            val ys = if (xyz != null && xyz.x.isNotEmpty()) resampleFlipY(xyz.x, xyz.y) else List(SAMPLE_X.size) { if (idx == 0) 6f else -6f }
            RoadEdgeData(y = ys, std = std)
        }
        return ModelGeometry(x = SAMPLE_X, pathY = pathY, lanes = lanes, roadEdges = edges)
    }

    internal fun buildTrackedObjects(
        vEgoMs: Float,
        rs: DecodedRadarState?,
        points: List<DecodedRadarPoint>,
        model: ModelGeometry = ModelGeometry(),
        leftLaneCode: Int = 0,
        rightLaneCode: Int = 0,
        nowMs: Long = System.currentTimeMillis(),
    ): List<TrackedObject> {
        val out = ArrayList<TrackedObject>(12)
        fun isDup(d: Float, y: Float, dt: Float = 3.2f, yt: Float = 1.35f): Boolean =
            out.any { abs(it.dRel - d) < dt && abs(it.yRel - y) < yt }

        // Evict stale raw track history (> 1.2s unseen) so ID reuse starts clean
        val staleIt = rawTrackHistory.entries.iterator()
        while (staleIt.hasNext()) {
            val m = staleIt.next().value
            if (nowMs - m.lastSeenMs > RAW_TRACK_STALE_MS || nowMs < m.lastSeenMs - 5_000L) {
                staleIt.remove()
            }
        }

        if (rs != null) {
            // Tier 1: Primary ego-lane leads (ALWAYS kept even when stopped at 0 km/h!)
            val primaryLeads = listOf(
                Triple(rs.leadOne, "lead1", 101),
                Triple(rs.leadTwo, "lead2", 102),
            )
            for ((ld, role, fallbackId) in primaryLeads) {
                if (!ld.status || ld.dRel !in 1f..110f || abs(ld.yRel) > 9.5f) continue
                if (isDup(ld.dRel, ld.yRel, 2.2f, 1.0f)) continue
                val tid = if (ld.radarTrackId > 0) ld.radarTrackId else fallbackId
                out.add(
                    TrackedObject(
                        id = tid,
                        role = role,
                        kind = "car",
                        source = if (ld.radar) "frontRadar" else "vision",
                        dRel = ld.dRel,
                        yRel = ld.yRel,
                        vRel = ld.vRel,
                        yvRel = ld.vLat,
                        vAbsKph = (ld.vLead * 3.6f).coerceAtLeast(0f),
                        aRel = ld.aRel,
                        prob = ld.modelProb.coerceIn(0.3f, 1f),
                    )
                )
            }

            // Promote k8 radarState.leadsCenter[1] to lead2 (앞의 앞차) when leadTwo is unset!
            if (out.none { it.role == "lead2" } && rs.leadsCenter.size >= 2) {
                val lead1D = out.firstOrNull { it.role == "lead1" }?.dRel ?: 6f
                for (cand in rs.leadsCenter.drop(1)) {
                    if (!cand.status || cand.dRel < lead1D + 6f || cand.dRel > 108f) continue
                    if (vEgoMs > 5f && cand.vLead < 2.5f) continue
                    if (isDup(cand.dRel, cand.yRel, 3.0f, 1.2f)) continue
                    out.add(
                        TrackedObject(
                            id = if (cand.radarTrackId > 0) cand.radarTrackId else 102,
                            role = "lead2",
                            kind = "car",
                            source = if (cand.radar) "frontRadar" else "vision",
                            dRel = cand.dRel,
                            yRel = cand.yRel,
                            vRel = cand.vRel,
                            yvRel = cand.vLat,
                            vAbsKph = (cand.vLead * 3.6f).coerceAtLeast(0f),
                            aRel = cand.aRel,
                            prob = cand.modelProb.coerceIn(0.3f, 1f),
                        )
                    )
                    break
                }
            }

            // Tier 2: Adjacent-lane leads from radarState (leadLeft/leadRight + leadsLeft/leadsRight,
            // matching CarrotPilot external monitor `road_overlay_lead_model.js` + `cluster_scene.py`).
            // Reject static radar-only sidewalk/curb clutter outside roadEdges!
            val sideCandidates = ArrayList<Pair<DecodedRadarLead, Pair<String, Int>>>(6)
            sideCandidates.add(rs.leadLeft to ("left_lead" to 103))
            sideCandidates.add(rs.leadRight to ("right_lead" to 104))
            rs.leadsLeft.take(2).forEachIndexed { i, ld -> sideCandidates.add(ld to ("left_lead" to (110 + i))) }
            rs.leadsRight.take(2).forEachIndexed { i, ld -> sideCandidates.add(ld to ("right_lead" to (120 + i))) }

            for ((ld, roleAndId) in sideCandidates) {
                if (out.size >= MAX_DISPLAY_VEHICLES) break
                val (role, fallbackId) = roleAndId
                if (!ld.status || ld.dRel !in 1.5f..95f || abs(ld.yRel) > 7.2f) continue
                val vAbsKph = ld.vLead * 3.6f
                // Reject oncoming traffic
                if (vAbsKph <= -RADAR_STATIC_SPEED_KPH) continue
                // Reject points outside roadEdges / yellow curb line (prevents roadside poles & bollards!)
                if (isOutsideRoadBoundary(ld.dRel, ld.yRel, model, leftLaneCode, rightLaneCode, edgeClearanceM = 0.25f)) continue
                // Adjacent radar-only lead must either have vision confirmation OR move >= 8 km/h
                val hasVision = !ld.radar || ld.modelProb >= 0.35f
                val isMoving = vAbsKph >= RADAR_STATIC_SPEED_KPH
                if (!hasVision && !isMoving) continue
                if (isDup(ld.dRel, ld.yRel, 4.6f, 1.45f)) continue
                val tid = if (ld.radarTrackId > 0) ld.radarTrackId else fallbackId
                out.add(
                    TrackedObject(
                        id = tid,
                        role = role,
                        kind = "car",
                        source = if (ld.radar) "frontRadar" else "vision",
                        dRel = ld.dRel,
                        yRel = ld.yRel,
                        vRel = ld.vRel,
                        yvRel = ld.vLat,
                        vAbsKph = vAbsKph.coerceAtLeast(0f),
                        aRel = ld.aRel,
                        prob = ld.modelProb.coerceIn(0.3f, 1f),
                    )
                )
            }
        }

        // Tier 3: Raw `liveTracks` (frontRadar & corner235/180/430) — strict CarrotPilot `cluster_scene.py` rules:
        //  - Must be `measured == true` (never unmeasured predicted ghosts)
        //  - Must lie strictly INSIDE `modelV2.roadEdges` & yellow divider/curb (`>= 0.50m` clearance)
        //  - Must NEVER promote stationary roadside bollards/poles/guardrails (`vAbsKph < 8 km/h`),
        //    even when ego is stopped at 0 km/h! Requires sustained motion >= 8 km/h across multiple frames.
        //  - Deduplicated with realistic vehicle spacing (5.8m x 1.55m) and capped at 10 total vehicles.
        val sortedPts = points.sortedBy { abs(it.dRel) + abs(it.yRel) * 2.5f }
        for (p in sortedPts) {
            if (p.source == "scc" || p.trackId <= 0 || !p.measured) continue
            if (p.dRel !in -20f..95f || abs(p.yRel) > 7.2f) continue
            if (p.dRel in -3.2f..3.0f && abs(p.yRel) < 1.55f) continue

            val vAbsMs = vEgoMs + p.vRel
            val vAbsKph = vAbsMs * 3.6f
            // Reject oncoming traffic (moving toward ego)
            if (vAbsKph <= -RADAR_STATIC_SPEED_KPH || (vEgoMs > 3f && p.vRel < -vEgoMs * 1.15f)) continue

            // Road-edge & yellow curb/divider rejection (eliminates sidewalk bollards, poles, guardrails!)
            if (isOutsideRoadBoundary(p.dRel, p.yRel, model, leftLaneCode, rightLaneCode, edgeClearanceM = ROAD_EDGE_HARD_CLEARANCE_M)) {
                continue
            }
            // Extra clearance near road edge for slow/stationary reflections (`cluster_scene.py` 1.05m rule)
            if (vAbsKph < 18.0f && isOutsideRoadBoundary(p.dRel, p.yRel, model, leftLaneCode, rightLaneCode, edgeClearanceM = ROAD_EDGE_SLOW_CLEARANCE_M)) {
                continue
            }

            // Temporal motion & persistence tracking per trackId
            val isCornerRear = p.source.startsWith("corner") && p.dRel <= 2.5f
            val mem = rawTrackHistory.getOrPut(p.trackId) { RawTrackMemory() }
            mem.lastSeenMs = nowMs
            mem.validCount++
            if (vAbsKph >= RADAR_STATIC_SPEED_KPH) {
                mem.movingCount++
                val minMovingFrames = if (isCornerRear) 2 else 4
                if (mem.movingCount >= minMovingFrames) {
                    mem.everConfirmedMoving = true
                }
            }

            if (out.size >= MAX_DISPLAY_VEHICLES) continue

            // Gate 1: Never promote an object that has NEVER been observed moving >= 8 km/h!
            if (!mem.everConfirmedMoving) continue

            // Gate 2: Require multi-frame persistence (stricter for outer/far raw points)
            val minValidFrames = when {
                isCornerRear -> 2
                p.dRel > 45f || abs(p.yRel) > 4.6f -> 6
                else -> 4
            }
            if (mem.validCount < minValidFrames) continue

            // Gate 3: If a previously-moving vehicle slowed to a stop, keep only if well inside road & near
            if (vAbsKph < RADAR_STATIC_SPEED_KPH && p.dRel !in -12f..55f) continue

            // Gate 4: Realistic vehicle spacing deduplication (no bumper-stacked phantom cars!)
            if (isDup(p.dRel, p.yRel, RAW_VEHICLE_DEDUP_LONG_M, RAW_VEHICLE_DEDUP_LAT_M)) continue

            val role = when {
                p.dRel in -20f..2.5f && p.yRel in 1.55f..5.6f -> "left_rear"
                p.dRel in -20f..2.5f && p.yRel in -5.6f..-1.55f -> "right_rear"
                p.dRel > 2.5f && p.dRel <= 45f && p.yRel in 1.6f..5.4f -> "left_lead"
                p.dRel > 2.5f && p.dRel <= 45f && p.yRel in -5.4f..-1.6f -> "right_lead"
                else -> "surround"
            }
            out.add(
                TrackedObject(
                    id = p.trackId,
                    role = role,
                    kind = "car",
                    source = p.source,
                    dRel = p.dRel,
                    yRel = p.yRel,
                    vRel = p.vRel,
                    vAbsKph = vAbsKph.coerceAtLeast(0f),
                    prob = 0.9f,
                )
            )
        }
        return out
    }

    /**
     * Checks whether `(dRel, yRel)` lies outside the drivable same-direction road surface defined by
     * `modelV2.roadEdges` and CAN yellow divider / yellow curb / barrier lane codes.
     * Coordinates: `+Y` = left, `-Y` = right.
     */
    private fun isOutsideRoadBoundary(
        dRel: Float,
        yRel: Float,
        model: ModelGeometry,
        leftLaneCode: Int,
        rightLaneCode: Int,
        edgeClearanceM: Float,
    ): Boolean {
        val xs = model.x
        if (xs.size < 2) return false
        val d = dRel.coerceAtLeast(0f)

        // Left yellow center line or left barrier -> hard left wall
        val leftColor = leftLaneCode / 10
        val leftType = leftLaneCode % 10
        val l1 = model.lanes.getOrNull(1)
        if ((leftColor == 2 || (leftLaneCode > 0 && (leftType == 3 || leftType == 8))) && l1 != null && l1.y.size == xs.size) {
            val l1Y = sampleModelCurve(xs, l1.y, d)
            if (yRel > l1Y + 0.15f) return true
        }

        // Right yellow curb line or right road-edge/barrier -> hard right wall (blocks sidewalk bollards!)
        val rightColor = rightLaneCode / 10
        val rightType = rightLaneCode % 10
        val l2 = model.lanes.getOrNull(2)
        if ((rightColor == 2 || (rightLaneCode > 0 && (rightType == 3 || rightType == 8))) && l2 != null && l2.y.size == xs.size) {
            val l2Y = sampleModelCurve(xs, l2.y, d)
            if (yRel < l2Y - 0.15f) return true
        }

        // ModelV2 left & right road edges (curbs, sidewalks, guardrails)
        val leftEdge = model.roadEdges.getOrNull(0)
        if (leftEdge != null && leftEdge.std < 1.25f && leftEdge.y.size == xs.size) {
            val leftEdgeY = sampleModelCurve(xs, leftEdge.y, d)
            if (yRel > leftEdgeY - edgeClearanceM) return true
        }
        val rightEdge = model.roadEdges.getOrNull(1)
        if (rightEdge != null && rightEdge.std < 1.25f && rightEdge.y.size == xs.size) {
            val rightEdgeY = sampleModelCurve(xs, rightEdge.y, d)
            if (yRel < rightEdgeY + edgeClearanceM) return true
        }
        return false
    }

    private fun sampleModelCurve(xs: List<Float>, ys: List<Float>, d: Float): Float {
        if (xs.isEmpty() || ys.isEmpty()) return 0f
        if (d <= xs.first()) return ys.first()
        if (d >= xs.last()) return ys.last()
        var lo = 0
        var hi = xs.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (xs[mid] <= d) lo = mid else hi = mid
        }
        val span = (xs[hi] - xs[lo]).coerceAtLeast(1e-4f)
        val frac = (d - xs[lo]) / span
        return ys[lo] + (ys[hi] - ys[lo]) * frac
    }

    private fun buildNaviState(cn: DecodedCarrotNavi?, cm: DecodedCarrotMan?): NaviState {
        // Priority #1: k8 External Monitor `carrotNavi` (already structured!)
        if (cn != null && cn.connected && (cn.guidanceCurrent.present || cn.guidanceActive || cn.laneCurrent.present || cn.roadLimitKph > 0)) {
            val g = cn.guidanceCurrent
            val turn = if (g.present) mapTbtTurnCode(g.turnType) else "straight"
            val distM = if (g.present) g.distanceM.toFloat().coerceAtLeast(0f) else 0f
            val road = g.roadName.ifBlank { cn.vehicleRoadName }.ifBlank { cm?.roadName ?: "" }
            val tbt = g.mainText.ifBlank { road }.ifBlank { "외부모니터 경로 안내" }
            val limit = when {
                cn.roadLimitKph > 0 -> cn.roadLimitKph
                cm != null && cm.roadLimitSpeed > 0 -> cm.roadLimitSpeed
                else -> 0
            }
            val camera = when {
                cn.sectionActive && cn.sectionSpeedLimitKph > 0 -> SpeedCameraState(
                    active = true,
                    type = "section",
                    limitKph = cn.sectionSpeedLimitKph,
                    distM = cn.sectionRemainDistM.coerceAtLeast(0f),
                    label = "구간단속 ${cn.sectionSpeedLimitKph}km/h · 평균 ${cn.sectionAverageKph.roundToInt()}",
                    sectionAvgKph = cn.sectionAverageKph,
                    sectionProgress = cn.sectionProgress,
                )
                cn.sdiPresent && (cn.sdiSpeedKph > 0 || cn.sdiDistM > 0) -> {
                    val lim = cn.sdiSpeedKph.takeIf { it > 0 } ?: limit
                    val sdiLabel = when (cn.sdiType) {
                        20 -> if (lim > 0) "보호구역 ${lim}km/h" else "교통약자 보호구역"
                        22 -> "과속방지턱"
                        75, 76 -> if (lim > 0) "후면단속 ${lim}km/h" else "후면 무인단속"
                        else -> if (lim > 0) "단속카메라 ${lim}km/h" else "전방 안전운전 주의"
                    }
                    SpeedCameraState(
                        active = true,
                        type = if (cn.sdiType == 22) "bump" else "speed",
                        limitKph = lim,
                        distM = cn.sdiDistM.toFloat().coerceAtLeast(0f),
                        label = sdiLabel,
                    )
                }
                cn.secSdiPresent && cn.secSdiSpeedKph > 0 -> SpeedCameraState(
                    active = true,
                    type = "speed",
                    limitKph = cn.secSdiSpeedKph,
                    distM = cn.secSdiDistM.toFloat().coerceAtLeast(0f),
                    label = "전방 단속 ${cn.secSdiSpeedKph}km/h",
                )
                else -> SpeedCameraState()
            }
            val recLanes = CarrotNavi7714Poller.resolveRecommendedLanes(
                count = cn.laneCurrent.count,
                available = cn.laneCurrent.available,
                etcInfo = emptyList(),
                turnInfo = emptyList(),
                turnType = turn,
            )
            val laneGuidance = LaneGuidanceState(
                present = cn.laneCurrent.present && cn.laneCurrent.visible && cn.laneCurrent.count > 0 && recLanes.isNotEmpty(),
                count = cn.laneCurrent.count,
                currentLane = -1,
                available = cn.laneCurrent.available,
                recommendedLanes = recLanes,
                distanceM = cn.laneCurrent.distanceM,
            )
            val gn = cn.guidanceNext
            val nextTurn = if (gn.present && (gn.distanceM > 0 || gn.mainText.isNotBlank())) {
                NextTurnState(
                    present = true,
                    turnType = mapTbtTurnCode(gn.turnType),
                    distM = gn.distanceM.toFloat().coerceAtLeast(0f),
                    text = gn.mainText.ifBlank { gn.roadName }.ifBlank { defaultTurnText(mapTbtTurnCode(gn.turnType)) },
                )
            } else {
                NextTurnState()
            }
            val signal = TrafficSignalState(
                visible = cn.signalVisible,
                distanceM = cn.signalDistM,
                redOn = cn.redOn,
                redRemainSec = cn.redRemainSec,
                greenOn = cn.greenOn,
                greenRemainSec = cn.greenRemainSec,
            )
            return NaviState(
                active = true,
                source = "carrot_navi",
                turnType = turn,
                distToTurnM = distM,
                roadName = road,
                tbtText = tbt,
                roadLimitKph = limit,
                etaSec = if (cn.routePresent && cn.remainTimeSec > 0) cn.remainTimeSec else g.timeSec,
                remainDistM = if (cn.routePresent) cn.remainDistM else 0,
                trafficState = if (cn.redOn) 1 else if (cn.greenOn) 2 else (cm?.trafficState ?: 0),
                offRoute = cn.offRoute,
                camera = camera,
                curve = CurveState(
                    active = cm?.vehicleNaviCurveIsRamp ?: false,
                    speedKph = cm?.vehicleNaviCurveSpeed ?: 0f,
                    isRamp = cm?.vehicleNaviCurveIsRamp ?: false,
                ),
                laneGuidance = laneGuidance,
                trafficSignal = signal,
                nextTurn = nextTurn,
                routePath = cn.routePath,
            )
        }

        // Priority #2: CarrotMan + Hyundai/Kia OEM vehicleNavi fallback
        if (cm != null) {
            val turnFromX = mapXTurnInfo(cm.xTurnInfo)
            val (turn, dist, tbt) = when {
                turnFromX != "straight" && cm.xDistToTurn > 0 ->
                    Triple(turnFromX, cm.xDistToTurn.toFloat(), cm.tbtMainText.ifBlank { defaultTurnText(turnFromX) })
                cm.vehicleNaviJunctionType == 1 -> {
                    val jt = if (cm.vehicleNaviJunctionSide == 1) "exit_left" else "exit_right"
                    val label = if (jt == "exit_left") "좌측 고속도로 진출로" else "우측 고속도로 진출로"
                    Triple(jt, cm.vehicleNaviJunctionDistance.toFloat().coerceAtLeast(0f), label)
                }
                cm.vehicleNaviJunctionType == 2 -> {
                    val jt = if (cm.vehicleNaviJunctionSide == 1) "slight_left" else "slight_right"
                    Triple(jt, cm.vehicleNaviJunctionDistance.toFloat().coerceAtLeast(0f), "전방 합류 구간")
                }
                else -> Triple("straight", 0f, cm.tbtMainText.ifBlank { cm.roadName.ifBlank { "주행 차로 유지" } })
            }
            val cam = when {
                cm.xSpdLimit > 0 && cm.xSpdDist > 0 -> SpeedCameraState(
                    active = true,
                    type = "speed",
                    limitKph = cm.xSpdLimit,
                    distM = cm.xSpdDist.toFloat(),
                    label = cm.sdiDescr.ifBlank { "과속단속 ${cm.xSpdLimit}km/h" },
                )
                cm.vehicleNaviSpeed > 0 -> SpeedCameraState(
                    active = true,
                    type = "speed",
                    limitKph = cm.vehicleNaviSpeed,
                    distM = dist.coerceAtLeast(100f),
                    label = "순정 내비 제한속도 ${cm.vehicleNaviSpeed}km/h",
                )
                else -> SpeedCameraState()
            }
            val cleanRoad = cm.roadName.takeIf { !it.startsWith("route=", ignoreCase = true) } ?: ""
            val active = turn != "straight" || cam.active || cm.roadLimitSpeed > 0 || cm.vehicleNaviActive
            return NaviState(
                active = active,
                source = if (active) "carrotman" else "none",
                turnType = turn,
                distToTurnM = dist,
                roadName = cleanRoad,
                tbtText = tbt.takeIf { !it.startsWith("route=", ignoreCase = true) } ?: "주행 차로 유지",
                roadLimitKph = cm.roadLimitSpeed.coerceAtLeast(0),
                etaSec = cm.goPosTimeSec.coerceAtLeast(0),
                remainDistM = cm.goPosDistM.coerceAtLeast(0),
                trafficState = cm.trafficState.coerceIn(0, 3),
                camera = cam,
                curve = CurveState(
                    active = cm.vehicleNaviCurveIsRamp || (cm.vehicleNaviCurveSpeed in 1f..85f),
                    speedKph = if (cm.vehicleNaviCurveSpeed in 1f..200f) cm.vehicleNaviCurveSpeed else 0f,
                    isRamp = cm.vehicleNaviCurveIsRamp,
                ),
            )
        }

        return NaviState()
    }

    // ── Helpers ──

    private fun sampleRouteY(pts: List<RoutePoint2D>, targetX: Float): Float {
        val fwd = pts.filter { it.x >= -2f }.sortedBy { it.x }
        if (fwd.isEmpty()) return 0f
        if (targetX <= fwd.first().x) return fwd.first().y
        if (targetX >= fwd.last().x) return fwd.last().y
        for (i in 0 until fwd.size - 1) {
            val p0 = fwd[i]
            val p1 = fwd[i + 1]
            if (targetX in p0.x..p1.x) {
                val span = (p1.x - p0.x).coerceAtLeast(0.01f)
                val t = ((targetX - p0.x) / span).coerceIn(0f, 1f)
                return p0.y + (p1.y - p0.y) * t
            }
        }
        return fwd.last().y
    }

    private fun resampleFlipY(xsSrc: List<Float>, ysSrc: List<Float>): List<Float> {
        val n = minOf(xsSrc.size, ysSrc.size)
        if (n == 0) return List(SAMPLE_X.size) { 0f }
        val out = ArrayList<Float>(SAMPLE_X.size)
        var j = 0
        for (tx in SAMPLE_X) {
            while (j < n - 2 && xsSrc[j + 1] < tx) j++
            val x0 = xsSrc[j]
            val x1 = xsSrc[minOf(j + 1, n - 1)]
            val y0 = ysSrc[j]
            val y1 = ysSrc[minOf(j + 1, n - 1)]
            val v = if (x1 <= x0 + 1e-5f) y0 else y0 + (y1 - y0) * ((tx - x0) / (x1 - x0)).coerceIn(0f, 1f)
            // Flip openpilot +right -> HUD JSON v1 +Y=left
            out.add((-v).coerceIn(-25f, 25f))
        }
        return out
    }

    private fun laneStyleFromCode(code: Int, defaultStyle: String): String {
        if (code <= 0) return defaultStyle
        val color = code / 10
        val ltype = code % 10
        val dashed = ltype == 0 || ltype == 5
        return when (color) {
            2 -> if (dashed) "yellow_dashed" else "yellow_solid"
            3 -> if (dashed) "blue_dashed" else "blue_solid"
            else -> if (dashed) "dashed" else "solid"
        }
    }

    private fun mapXTurnInfo(code: Int): String = when (code) {
        1 -> "left"
        2 -> "right"
        3 -> "exit_left"
        4 -> "exit_right"
        5 -> "slight_right"
        7 -> "uturn"
        else -> "straight"
    }

    /** Exact CarrotPilot k8 `turn_type_mapping` from `carrot_serv.py` (TMap / Naver TBT codes). */
    private fun mapTbtTurnCode(code: Int): String = mapTbtTurnCodeStatic(code)

    private fun defaultTurnText(turnType: String): String = when (turnType) {
        "exit_right" -> "우측 고속도로 출구"
        "exit_left" -> "좌측 고속도로 출구"
        "right" -> "우회전"
        "left" -> "좌회전"
        "uturn" -> "유턴"
        "slight_right" -> "오른쪽 방향"
        "slight_left" -> "왼쪽 방향"
        else -> "직진"
    }

    private fun isMagic(bytes: ByteArray, off: Int, magic: ByteArray): Boolean {
        if (off + 4 > bytes.size) return false
        return bytes[off] == magic[0] && bytes[off + 1] == magic[1] &&
            bytes[off + 2] == magic[2] && bytes[off + 3] == magic[3]
    }

    // ── Safe little-endian binary reader (handles schema evolution gracefully!) ──

    private class SafeLeReader(private val buf: ByteArray, start: Int, private val end: Int) {
        private val bb: ByteBuffer = ByteBuffer.wrap(buf, start, (end - start).coerceAtLeast(0))
            .order(ByteOrder.LITTLE_ENDIAN)

        fun has(n: Int): Boolean = bb.remaining() >= n
        fun bool(): Boolean = if (has(1)) bb.get().toInt() != 0 else false
        fun u8(): Int = if (has(1)) bb.get().toInt() and 0xFF else 0
        fun i16(): Int = if (has(2)) bb.short.toInt() else 0
        fun u16(): Int = if (has(2)) bb.short.toInt() and 0xFFFF else 0
        fun i32(): Int = if (has(4)) bb.int else 0
        fun u32(): Long = if (has(4)) bb.int.toLong() and 0xFFFFFFFFL else 0L
        fun u64(): Long = if (has(8)) bb.long else 0L
        fun f32(): Float = if (has(4)) bb.float.let { if (it.isFinite()) it else 0f } else 0f
        fun f64(): Double = if (has(8)) bb.double.let { if (it.isFinite()) it else 0.0 } else 0.0

        fun text(): String {
            val len = u16()
            if (len <= 0 || !has(len)) return ""
            val p = bb.position()
            bb.position(p + len)
            return String(buf, p, len, Charsets.UTF_8)
        }

        fun f32List(): List<Float> {
            val n = u16()
            if (n <= 0 || !has(n * 4)) return emptyList()
            return List(n) { f32() }
        }

        fun skipF32List() {
            val n = u16()
            val bytes = n * 4
            if (bytes > 0 && has(bytes)) bb.position(bb.position() + bytes)
        }

        fun i16List(): List<Int> {
            val n = u16()
            if (n <= 0 || !has(n * 2)) return emptyList()
            return List(n) { i16() }
        }

        fun u16CmList(): List<Float> {
            val n = u16()
            if (n <= 0 || !has(n * 2)) return emptyList()
            return List(n) { (bb.short.toInt() and 0xFFFF) / 100f }
        }

        fun skipI16CmList() {
            val n = u16()
            val bytes = n * 2
            if (bytes > 0 && has(bytes)) bb.position(bb.position() + bytes)
        }

        fun i16MmList(): List<Float> {
            val n = u16()
            if (n <= 0 || !has(n * 2)) return emptyList()
            return List(n) { bb.short.toInt() / 1000f }
        }

        fun xyz(): XyzData = XyzData(u16CmList(), i16MmList(), i16MmList())

        fun skipXyz() {
            repeat(3) {
                val n = u16()
                val bytes = n * 2
                if (bytes > 0 && has(bytes)) bb.position(bb.position() + bytes)
            }
        }

        fun coordList(): List<Pair<Double, Double>> {
            val n = u8()
            if (n <= 0 || !has(16)) return emptyList()
            val lat0 = f64()
            val lon0 = f64()
            val out = ArrayList<Pair<Double, Double>>(n)
            out.add(lat0 to lon0)
            for (i in 1 until n) {
                if (!has(8)) break
                val dLat = f32().toDouble()
                val dLon = f32().toDouble()
                out.add((lat0 + dLat) to (lon0 + dLon))
            }
            return out
        }
    }

    // ── Internal decoded structs ──
    private data class XyzData(val x: List<Float>, val y: List<Float>, val z: List<Float>)
    private data class DecodedCarState(
        val vEgoMs: Float, val aEgoMs2: Float, val vEgoClusterMs: Float, val vCruiseCluster: Float,
        val steerAngleDeg: Float, val brakePressed: Boolean, val leftBlindspot: Boolean,
        val rightBlindspot: Boolean, val leftLaneLine: Int, val rightLaneLine: Int,
        val gear: String, val leftBlinker: Boolean, val rightBlinker: Boolean, val carrotCruise: Int,
    )
    private data class DecodedSelfdriveState(
        val enabled: Boolean, val personalityIdx: Int, val alertStatus: String,
        val alertText1: String, val alertText2: String,
    )
    private data class DecodedCarControl(
        val latActive: Boolean, val longActive: Boolean,
        val steerDeg: Float, val accel: Float, val curvature: Float,
    )
    private data class DecodedLateralPlan(val laneChangeState: String, val laneChangeDir: String)
    private data class DecodedModelV2(
        val position: XyzData, val laneLines: List<XyzData>, val laneLineProbs: List<Float>,
        val roadEdges: List<XyzData>, val roadEdgeStds: List<Float>,
    )
    internal data class DecodedRadarLead(
        val dRel: Float, val yRel: Float, val vRel: Float, val aRel: Float, val vLead: Float,
        val vLat: Float, val fcw: Boolean, val status: Boolean, val modelProb: Float,
        val radar: Boolean, val radarTrackId: Int,
    )
    internal data class DecodedRadarState(
        val leadOne: DecodedRadarLead, val leadTwo: DecodedRadarLead,
        val leadRight: DecodedRadarLead, val leadLeft: DecodedRadarLead,
        val leadsLeft: List<DecodedRadarLead>, val leadsCenter: List<DecodedRadarLead>,
        val leadsRight: List<DecodedRadarLead>,
    )
    internal data class DecodedRadarPoint(
        val trackId: Int, val dRel: Float, val yRel: Float, val vRel: Float,
        val measured: Boolean, val source: String,
    )
    private data class DecodedCarrotMan(
        val activeCarrot: Int, val roadLimitSpeed: Int, val xSpdType: Int, val xSpdLimit: Int,
        val xSpdDist: Int, val xTurnInfo: Int, val xDistToTurn: Int, val atcType: String,
        val roadName: String, val tbtMainText: String, val desiredSpeed: Int, val trafficState: Int,
        val goPosDistM: Int, val goPosTimeSec: Int, val sdiDescr: String, val desiredSource: String,
        val vehicleNaviActive: Boolean, val vehicleNaviSpeed: Int, val vehicleNaviSectionActive: Boolean,
        val vehicleNaviCurveSpeed: Float, val vehicleNaviCurveIsRamp: Boolean,
        val vehicleNaviJunctionType: Int, val vehicleNaviJunctionSide: Int, val vehicleNaviJunctionDistance: Int,
    )
    private data class DecodedNaviGuidance(
        val present: Boolean, val distanceM: Int, val timeSec: Int, val turnType: Int,
        val roadName: String, val mainText: String, val pointValid: Boolean,
    )
    private data class DecodedNaviLane(
        val present: Boolean, val count: Int, val distanceM: Int, val visible: Boolean, val available: List<Int>,
    )
    private data class DecodedCarrotNavi(
        val connected: Boolean, val vehicleRoadName: String,
        val guidanceCurrent: DecodedNaviGuidance, val guidanceNext: DecodedNaviGuidance,
        val laneCurrent: DecodedNaviLane, val roadLimitKph: Int,
        val sdiPresent: Boolean, val sdiType: Int, val sdiDistM: Int, val sdiSpeedKph: Int,
        val secSdiPresent: Boolean, val secSdiDistM: Int, val secSdiSpeedKph: Int,
        val sectionActive: Boolean, val sectionSpeedLimitKph: Int, val sectionAverageKph: Float,
        val sectionRemainDistM: Float, val sectionProgress: Float,
        val signalVisible: Boolean, val signalDistM: Int,
        val redOn: Boolean, val redRemainSec: Int, val greenOn: Boolean, val greenRemainSec: Int,
        val routePresent: Boolean, val remainDistM: Int, val remainTimeSec: Int,
        val guidanceActive: Boolean, val offRoute: Boolean, val routePath: List<RoutePoint2D>,
    )

    companion object {
        private val MAGIC_CVS1 = byteArrayOf('C'.code.toByte(), 'V'.code.toByte(), 'S'.code.toByte(), '1'.code.toByte())
        private val MAGIC_CVB1 = byteArrayOf('C'.code.toByte(), 'V'.code.toByte(), 'B'.code.toByte(), '1'.code.toByte())

        const val SID_CAR_STATE = 1
        const val SID_CARROT_MAN = 5
        const val SID_SELFDRIVE_STATE = 6
        const val SID_MODEL_V2 = 9
        const val SID_LATERAL_PLAN = 12
        const val SID_RADAR_STATE = 13
        const val SID_CAR_CONTROL = 14
        const val SID_LIVE_TRACKS = 18
        const val SID_CARROT_NAVI = 21

        const val COMPACT_SERVICES_QUERY =
            "carState,selfdriveState,carControl,lateralPlan,modelV2,radarState,liveTracks,carrotMan,carrotNavi"

        // CarrotPilot external monitor (`cluster_scene.py`) calibrated vehicle promotion thresholds
        private const val RAW_TRACK_STALE_MS = 1_200L
        private const val RADAR_STATIC_SPEED_KPH = 8.0f
        private const val ROAD_EDGE_HARD_CLEARANCE_M = 0.50f
        private const val ROAD_EDGE_SLOW_CLEARANCE_M = 1.05f
        private const val RAW_VEHICLE_DEDUP_LONG_M = 5.8f
        private const val RAW_VEHICLE_DEDUP_LAT_M = 1.55f
        private const val MAX_DISPLAY_VEHICLES = 10

        fun mapTbtTurnCodeStatic(code: Int): String = when (code) {
            12, 16, 139 -> "left"
            13, 19, 133, 134, 135 -> "right"
            102, 105, 112, 115, 7, 44, 17, 75, 76, 118 -> "exit_left"
            101, 104, 111, 114, 6, 43, 73, 74, 123, 124, 117 -> "exit_right"
            131, 132 -> "slight_right"
            136, 137, 138, 140, 141 -> "slight_left"
            14 -> "uturn"
            else -> "straight"
        }

        private val SAMPLE_X = listOf(0f, 2.5f, 5f, 8f, 12f, 16f, 22f, 28f, 35f, 44f, 54f, 65f, 76f, 88f, 100f)
        private val GEAR_ENUM = listOf("D", "P", "D", "N", "R", "D", "D", "D", "D", "D")
        private val ALERT_STATUS_ENUM = listOf("normal", "warning", "critical")
        private val LC_STATE_ENUM = listOf("off", "preLaneChange", "laneChangeStarting", "laneChangeFinishing")
        private val LC_DIR_ENUM = listOf("none", "left", "right")
        private val RADAR_SRC_ENUM = listOf("frontRadar", "scc", "corner235", "corner180", "corner430")

        /**
         * Normalizes user input such as `100.96.185.76:7000` or `ws://100.96.185.76:7000`
         * directly into CarrotPilot k8's native port-7000 compact_state WebSocket URL,
         * while preserving explicit `/ws/hud` Mock URLs untouched.
         */
        fun normalizeUrl(raw: String): String {
            var s = raw.trim()
            if (s.isEmpty()) return s
            if (!s.startsWith("ws://") && !s.startsWith("wss://") && !s.startsWith("http://") && !s.startsWith("https://")) {
                s = "ws://$s"
            }
            if (s.startsWith("http://")) s = "ws://" + s.removePrefix("http://")
            if (s.startsWith("https://")) s = "wss://" + s.removePrefix("https://")
            val schemeEnd = s.indexOf("://") + 3
            val pathStart = s.indexOf('/', schemeEnd)
            val hostPort = if (pathStart < 0) s.substring(schemeEnd) else s.substring(schemeEnd, pathStart)
            val path = if (pathStart < 0) "" else s.substring(pathStart)

            // If user provided bare host or port 7000 root, auto-wire /ws/compact_state!
            if (path.isEmpty() || path == "/") {
                val hp = if (':' in hostPort) hostPort else "$hostPort:7000"
                return "${s.substring(0, schemeEnd)}$hp/ws/compact_state?services=$COMPACT_SERVICES_QUERY"
            }
            if (path.startsWith("/ws/compact_state") && !path.contains("services=")) {
                val sep = if ('?' in path) '&' else '?'
                return "$s${sep}services=$COMPACT_SERVICES_QUERY"
            }
            return s
        }
    }
}
