package com.carrothud.app.data.ws

import com.carrothud.app.data.model.EgoState
import com.carrothud.app.data.model.HudTelemetryFrame
import com.carrothud.app.data.model.LaneGuidanceState
import com.carrothud.app.data.model.LaneLineData
import com.carrothud.app.data.model.ModelGeometry
import com.carrothud.app.data.model.NaviState
import com.carrothud.app.data.model.RoadEdgeData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CanLanePositionTest {

    private val sampleX = listOf(0f, 4f, 8f, 12f, 16f, 24f, 40f, 70f)

    private fun sampleModel(
        leftY: Float = 1.75f,
        rightY: Float = -1.75f,
        leftEdgeY: Float = 5.5f,
        rightEdgeY: Float = -5.5f,
    ): ModelGeometry = ModelGeometry(
        x = sampleX,
        pathY = List(sampleX.size) { 0f },
        lanes = listOf(
            LaneLineData(List(sampleX.size) { leftY + 3.5f }, 0.7f, "dashed"),
            LaneLineData(List(sampleX.size) { leftY }, 0.9f, "dashed"),
            LaneLineData(List(sampleX.size) { rightY }, 0.9f, "dashed"),
            LaneLineData(List(sampleX.size) { rightY - 3.5f }, 0.7f, "dashed"),
        ),
        roadEdges = listOf(
            RoadEdgeData(List(sampleX.size) { leftEdgeY }, 0.3f),
            RoadEdgeData(List(sampleX.size) { rightEdgeY }, 0.3f),
        ),
    )

    @Test
    fun decodesRealPycapnpK8StockLaneGeometryFixture() {
        val stream = javaClass.classLoader!!.getResourceAsStream("k8_raw_carstate_1b5.capnp.bin")
        assertNotNull("k8_raw_carstate_1b5.capnp.bin fixture missing", stream)
        val bytes = stream!!.readBytes()

        val decoded = RawCarStateCanClient.decodeEventCarState(bytes, nowMs = 50_000L)
        assertNotNull("Pure-Kotlin Cap'n Proto decoder failed to parse Event.carState", decoded)
        decoded!!

        assertEquals(987654320000L, decoded.receivedMonoTime)
        assertTrue(decoded.leftValid)
        assertTrue(decoded.rightValid)
        assertEquals(-1.35f, decoded.leftPositionM, 0.002f)
        assertEquals(1.82f, decoded.rightPositionM, 0.002f)
        assertEquals(3, decoded.leftQuality)
        assertEquals(2, decoded.rightQuality)
        assertEquals(21, decoded.leftLaneLine)
        assertEquals(10, decoded.rightLaneLine)
        assertEquals(2, decoded.vehicleNaviJunctionLane)
    }

    @Test
    fun anchorsNearFieldLanesToCan1b5AndPreservesFarModel() {
        val rawCan = RawCanCarStateSnapshot(
            updatedAtMs = 10_000L,
            receivedMonoTime = 999L,
            leftValid = true,
            rightValid = true,
            leftPositionM = -1.35f,  // left line is 1.35m left of car -> +1.35m in HUD +Y=left
            rightPositionM = 1.82f,  // right line is 1.82m right of car -> -1.82m in HUD +Y=left
            leftQuality = 3,
            rightQuality = 3,
            leftLaneLine = 21,
            rightLaneLine = 10,
        )
        val base = HudTelemetryFrame(
            ego = EgoState(vEgoKph = 60f, leftLaneLine = 21, rightLaneLine = 10),
            model = sampleModel(leftY = 1.75f, rightY = -1.75f),
            navi = NaviState(
                active = true,
                source = "carrot_navi",
                turnType = "right",
                laneGuidance = LaneGuidanceState(
                    present = true,
                    count = 2,
                    turnInfo = listOf(2, 40),
                    recommendedLanes = listOf(2),
                ),
            ),
        )

        val fused = CanLanePositionFusion.fuse(base, rawCan, nowMs = 10_200L)

        // Ego CAN lanePos populated from 0x1B5
        assertTrue(fused.ego.lanePos.active)
        assertEquals("can_1b5", fused.ego.lanePos.source)
        assertEquals(1.35f, fused.ego.lanePos.leftDistM, 0.01f)
        assertEquals(1.82f, fused.ego.lanePos.rightDistM, 0.01f)
        assertEquals(3.17f, fused.ego.lanePos.laneWidthM, 0.01f)
        assertEquals(-0.235f, fused.ego.lanePos.lateralOffsetM, 0.01f) // slightly left of center

        // Near-field d=0m matches CAN 1B5 exact positions; far-field d>=24m preserves original modelV2!
        assertEquals(1.35f, fused.model.lanes[1].y[0], 0.01f)
        assertEquals(-1.82f, fused.model.lanes[2].y[0], 0.01f)
        assertEquals(1.75f, fused.model.lanes[1].y[5], 0.01f) // d=24m
        assertEquals(-1.75f, fused.model.lanes[2].y[5], 0.01f)

        // Yellow center line on left (code 21) locks current lane to Lane 1 (CAN)!
        assertEquals(1, fused.navi.laneGuidance.currentLane)
        assertEquals("can", fused.navi.laneGuidance.currentLaneSource)
    }

    @Test
    fun estimatesCurrentLaneFromCanBoundariesAndRoadEdges() {
        val lg3 = LaneGuidanceState(present = true, count = 3, recommendedLanes = listOf(3))

        // Right barrier -> rightmost lane (3)
        val rightBarrier = CanLanePositionFusion.estimateCurrentLane(
            lg = lg3, leftLaneCode = 10, rightLaneCode = 18, junctionLane = 0,
            model = sampleModel(), lanePos = com.carrothud.app.data.model.CanLanePositionState(), onroad = true,
        )
        assertEquals(3 to "can", rightBarrier)

        // Right blue bus lane -> adjacent lane (count - 1 = 2)
        val rightBus = CanLanePositionFusion.estimateCurrentLane(
            lg = lg3, leftLaneCode = 10, rightLaneCode = 31, junctionLane = 0,
            model = sampleModel(), lanePos = com.carrothud.app.data.model.CanLanePositionState(), onroad = true,
        )
        assertEquals(2 to "can", rightBus)

        // CAN vehicleNaviJunctionLane takes precedence over vision
        val junction = CanLanePositionFusion.estimateCurrentLane(
            lg = lg3, leftLaneCode = 10, rightLaneCode = 10, junctionLane = 2,
            model = sampleModel(), lanePos = com.carrothud.app.data.model.CanLanePositionState(), onroad = true,
        )
        assertEquals(2 to "can", junction)

        // Middle lane on 4-lane road via roadEdges geometry (2 lanes left ~7.0m, 1 lane right ~3.5m -> Lane 3)
        val lg4 = LaneGuidanceState(present = true, count = 4, recommendedLanes = listOf(4))
        val visionLane3 = CanLanePositionFusion.estimateCurrentLane(
            lg = lg4, leftLaneCode = 10, rightLaneCode = 10, junctionLane = 0,
            model = sampleModel(leftY = 1.75f, rightY = -1.75f, leftEdgeY = 8.75f, rightEdgeY = -5.25f),
            lanePos = com.carrothud.app.data.model.CanLanePositionState(laneWidthM = 3.5f),
            onroad = true,
        )
        assertEquals(3 to "vision", visionLane3)
    }

    @Test
    fun derivesRawCarStateUrlProperly() {
        assertEquals(
            "ws://172.30.1.62:7000/ws/raw/carState",
            RawCarStateCanClient.deriveRawCarStateUrl("172.30.1.62:7000"),
        )
        assertNull(RawCarStateCanClient.deriveRawCarStateUrl("demo"))
        assertNull(RawCarStateCanClient.deriveRawCarStateUrl("ws://127.0.0.1:8765/ws/hud"))
    }
}
