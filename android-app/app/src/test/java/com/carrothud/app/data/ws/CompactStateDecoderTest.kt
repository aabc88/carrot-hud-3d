package com.carrothud.app.data.ws

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactStateDecoderTest {

    private fun readFixture(name: String): ByteArray {
        val stream = requireNotNull(javaClass.classLoader?.getResourceAsStream("compact_fixtures/$name")) {
            "Missing fixture: compact_fixtures/$name"
        }
        return stream.use { it.readBytes() }
    }

    @Test
    fun decodesRealK8OnroadBatchByteForByte() {
        val decoder = CompactStateDecoder()
        val batch = readFixture("k8_onroad_batch.cvb1")
        val frame = decoder.consumePacket(batch, nowMs = 1_000_000L)
        assertNotNull(frame)
        frame!!

        assertEquals("k8_7000", frame.source)
        assertEquals(67.0f, frame.ego.vEgoKph, 0.2f)
        assertEquals(80.0f, frame.ego.vCruiseKph, 0.1f)
        assertTrue(frame.control.latActive)

        // ModelV2 coordinate flip (-y -> +Y=left)
        assertEquals(15, frame.model.x.size)
        assertEquals(4, frame.model.lanes.size)
        assertEquals(1.44f, frame.model.lanes[1].y[0], 0.05f)
        assertEquals(-1.69f, frame.model.lanes[2].y[0], 0.05f)

        // Radar lead1
        val lead1 = frame.objects.firstOrNull { it.role == "lead1" }
        assertNotNull(lead1)
        assertEquals(54.69f, lead1!!.dRel, 0.1f)
        assertEquals(-0.75f, lead1.yRel, 0.05f)

        // CarrotMan OEM right exit junction
        assertTrue(frame.navi.active)
        assertEquals("carrotman", frame.navi.source)
        assertEquals("exit_right", frame.navi.turnType)
        assertEquals(489f, frame.navi.distToTurnM, 1f)
    }

    @Test
    fun decodesCarrotNaviExternalMonitorFrameAndOverridesCarrotMan() {
        val decoder = CompactStateDecoder()
        // Feed onroad batch first (carrotMan), then carrotNavi frame (external monitor)
        decoder.consumePacket(readFixture("k8_onroad_batch.cvb1"), nowMs = 1_000_000L)
        val frame = decoder.consumePacket(readFixture("k8_carrot_navi.cvs1"), nowMs = 1_000_500L)
        assertNotNull(frame)
        frame!!

        assertEquals("carrot_navi", frame.navi.source)
        assertEquals("exit_right", frame.navi.turnType)
        assertEquals(280f, frame.navi.distToTurnM, 0.5f)
        assertEquals("문학IC 오른쪽 출구", frame.navi.tbtText)
        assertEquals(80, frame.navi.roadLimitKph)
        assertEquals(12_400, frame.navi.remainDistM)
        assertEquals(780, frame.navi.etaSec)

        // Recommended lane guidance from external monitor!
        assertTrue(frame.navi.laneGuidance.present)
        assertEquals(4, frame.navi.laneGuidance.count)
        assertEquals(listOf(3, 4), frame.navi.laneGuidance.available)

        // Section speed camera
        assertTrue(frame.navi.camera.active)
        assertEquals("section", frame.navi.camera.type)
        assertEquals(80, frame.navi.camera.limitKph)
        assertEquals(1450f, frame.navi.camera.distM, 1f)

        // Traffic signal countdown
        assertTrue(frame.navi.trafficSignal.visible)
        assertTrue(frame.navi.trafficSignal.redOn)
        assertEquals(14, frame.navi.trafficSignal.redRemainSec)
    }

    @Test
    fun decodesRealLivePacketsCapturedFromComma4Port7000() {
        val decoder = CompactStateDecoder()
        var decodedCount = 0
        for (i in 0..2) {
            val pkt = readFixture("live_7000_$i.bin")
            val frame = decoder.consumePacket(pkt, nowMs = 2_000_000L + i * 100L)
            if (frame != null) {
                decodedCount++
                assertEquals("k8_7000", frame.source)
            }
        }
        assertEquals(3, decodedCount)
    }

    @Test
    fun decodesRealLiveNaverNaviPacketFromComma4Port7000() {
        val decoder = CompactStateDecoder()
        val pkt = readFixture("live_naver_active.bin")
        val frame = decoder.consumePacket(pkt, nowMs = 3_000_000L)
        assertNotNull(frame)
        frame!!

        assertEquals("k8_7000", frame.source)
        assertEquals("carrot_navi", frame.navi.source)
        assertEquals("left", frame.navi.turnType)
        assertTrue(frame.navi.distToTurnM > 0f)
        assertTrue(frame.navi.tbtText.contains("좌회전"))
        assertEquals(30, frame.navi.roadLimitKph)
        assertEquals("청능대로611번길", frame.navi.roadName)
        // Offroad default road canvas populated so 3D turn arrows still show cleanly!
        assertEquals(15, frame.model.x.size)
        assertEquals(4, frame.model.lanes.size)
        // 2nd TBT next-turn & real GPS 3D route polyline decoded directly from port 7000!
        assertTrue(frame.navi.nextTurn.present)
        assertEquals("right", frame.navi.nextTurn.turnType)
        assertTrue(frame.navi.nextTurn.text.contains("우회전"))
        assertTrue("Expected projected GPS route polyline >= 2 points", frame.navi.routePath.size >= 2)
    }

    @Test
    fun resolvesRecommendedLanesFromNaverTurnInfoBitmasks() {
        // Real Naver Map live packet: 2 lanes, available=[0,0], turn_info=[2 (Left), 40 (Straight+Right)], turn=right
        val recRight = CarrotNavi7714Poller.resolveRecommendedLanes(
            count = 2,
            available = listOf(0, 0),
            etcInfo = emptyList(),
            turnInfo = listOf(2, 40),
            turnType = "right",
        )
        assertEquals(listOf(2), recRight)

        val recLeft = CarrotNavi7714Poller.resolveRecommendedLanes(
            count = 2,
            available = listOf(0, 0),
            etcInfo = emptyList(),
            turnInfo = listOf(2, 40),
            turnType = "left",
        )
        assertEquals(listOf(1), recLeft)

        // Explicit k8 available bitmask [0, 8, 8, 0] -> lanes 2 & 3
        val recAvail = CarrotNavi7714Poller.resolveRecommendedLanes(
            count = 4,
            available = listOf(0, 8, 8, 0),
            etcInfo = emptyList(),
            turnInfo = emptyList(),
            turnType = "straight",
        )
        assertEquals(listOf(2, 3), recAvail)
    }

    @Test
    fun normalizesBareIpAndPort7000UrlsCleanly() {
        val expected = "ws://100.96.185.76:7000/ws/compact_state?services=${CompactStateDecoder.COMPACT_SERVICES_QUERY}"
        assertEquals(expected, CompactStateDecoder.normalizeUrl("100.96.185.76"))
        assertEquals(expected, CompactStateDecoder.normalizeUrl("100.96.185.76:7000"))
        assertEquals(expected, CompactStateDecoder.normalizeUrl("http://100.96.185.76:7000/"))
        assertEquals(expected, CompactStateDecoder.normalizeUrl("ws://100.96.185.76:7000/ws/compact_state"))
        // Mock JSON server URL remains untouched
        assertEquals("ws://192.168.0.10:7720/ws/hud", CompactStateDecoder.normalizeUrl("ws://192.168.0.10:7720/ws/hud"))
    }

    @Test
    fun rejectsStationarySidewalkBollardsAtRedLightWhileKeepingRealVehicles() {
        val decoder = CompactStateDecoder()
        val xs = listOf(0f, 5f, 10f, 20f, 40f, 80f)
        // Exact real-world red-light curb scene: ego in rightmost Lane 2 next to yellow curb & sidewalk bollards!
        val model = com.carrothud.app.data.model.ModelGeometry(
            x = xs,
            pathY = List(xs.size) { 0f },
            lanes = listOf(
                com.carrothud.app.data.model.LaneLineData(List(xs.size) { 5.0f }, 0.8f, "yellow_solid"),
                com.carrothud.app.data.model.LaneLineData(List(xs.size) { 1.5f }, 0.95f, "dashed"),
                com.carrothud.app.data.model.LaneLineData(List(xs.size) { -1.6f }, 0.95f, "yellow_solid"),
                com.carrothud.app.data.model.LaneLineData(List(xs.size) { -4.8f }, 0.4f, "solid"),
            ),
            roadEdges = listOf(
                com.carrothud.app.data.model.RoadEdgeData(List(xs.size) { 5.3f }, 0.25f),
                com.carrothud.app.data.model.RoadEdgeData(List(xs.size) { -1.8f }, 0.25f),
            ),
        )

        // 8 static metal bollards & poles along the right sidewalk (vRel=0, vEgo=0)
        val bollards = (1..8).map { i ->
            CompactStateDecoder.DecodedRadarPoint(
                trackId = 300 + i,
                dRel = 4f + i * 3.5f,
                yRel = -2.2f,
                vRel = 0f,
                measured = true,
                source = "frontRadar",
            )
        }
        // Plus a stationary unconfirmed pole inside the left lane (never moved >= 8 km/h)
        val staticPole = CompactStateDecoder.DecodedRadarPoint(
            trackId = 399,
            dRel = 18f,
            yRel = 3.2f,
            vRel = 0f,
            measured = true,
            source = "frontRadar",
        )
        // Plus a REAL moving car passing on the left lane (+3.2m left, 36 km/h = 10 m/s)
        val movingLeftCar = CompactStateDecoder.DecodedRadarPoint(
            trackId = 410,
            dRel = 16f,
            yRel = 3.2f,
            vRel = 10.0f,
            measured = true,
            source = "frontRadar",
        )
        // Plus a REAL stopped ego-lane lead1 directly ahead at the red light (radarState.leadOne)
        val stoppedLead1 = CompactStateDecoder.DecodedRadarLead(
            dRel = 9.5f, yRel = 0.05f, vRel = 0f, aRel = 0f, vLead = 0f, vLat = 0f,
            fcw = false, status = true, modelProb = 0.95f, radar = true, radarTrackId = 101,
        )
        val emptyLead = CompactStateDecoder.DecodedRadarLead(
            0f, 0f, 0f, 0f, 0f, 0f, false, false, 0f, false, -1,
        )
        val rs = CompactStateDecoder.DecodedRadarState(
            leadOne = stoppedLead1,
            leadTwo = emptyLead,
            leadRight = CompactStateDecoder.DecodedRadarLead(
                // Static bollard falsely picked up as radar-only leadRight outside yellow curb!
                dRel = 12f, yRel = -2.3f, vRel = 0f, aRel = 0f, vLead = 0f, vLat = 0f,
                fcw = false, status = true, modelProb = 0.05f, radar = true, radarTrackId = 302,
            ),
            leadLeft = emptyLead,
            leadsLeft = emptyList(),
            leadsCenter = listOf(stoppedLead1),
            leadsRight = emptyList(),
        )

        var lastOut = emptyList<com.carrothud.app.data.model.TrackedObject>()
        // Simulate 5 frames (250ms) stopped at 0 km/h
        for (f in 0 until 5) {
            lastOut = decoder.buildTrackedObjects(
                vEgoMs = 0f,
                rs = rs,
                points = bollards + staticPole + movingLeftCar,
                model = model,
                leftLaneCode = 10,
                rightLaneCode = 21, // solid yellow right curb
                nowMs = 10_000L + f * 50L,
            )
        }

        // ALL 8 sidewalk bollards + static pole + radar-only sidewalk leadRight MUST be rejected!
        assertTrue("Expected zero sidewalk bollards (301..308)", lastOut.none { it.id in 301..308 })
        assertTrue("Expected static never-moved pole (399) to be rejected", lastOut.none { it.id == 399 })
        // Stopped real ego-lane lead1 AND moving left-lane car MUST both remain!
        assertNotNull("Stopped real lead1 at red light must stay visible", lastOut.firstOrNull { it.role == "lead1" })
        assertNotNull("Moving car inside left lane must be promoted after persistence", lastOut.firstOrNull { it.id == 410 })
        assertEquals(2, lastOut.size)
    }
}
