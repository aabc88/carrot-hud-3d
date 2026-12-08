package com.carrothud.app.navi

import com.carrothud.app.data.model.HudTelemetryFrame
import com.carrothud.app.data.model.LaneGuidanceState
import com.carrothud.app.data.model.NaviState
import com.carrothud.app.data.model.SpeedCameraState
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationFusionTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun parseNaverHighwayExitAndCamera() {
        val snap = NaverNaviParser.parse(
            texts = listOf(
                "420m 앞 판교IC 오른쪽 고속도로 출구",
                "고정식 과속단속 100km/h 350m 앞",
                "18.4km 남음 · 19분",
            ),
            nowMs = 10_000L,
        )
        assertNotNull(snap)
        assertEquals("exit_right", snap!!.turnType)
        assertEquals(420f, snap.distToTurnM, 0.5f)
        assertEquals(18_400, snap.remainDistM)
        assertEquals(19 * 60, snap.etaSec)
        assertTrue(snap.camera.active)
        assertEquals("speed", snap.camera.type)
        assertEquals(100, snap.camera.limitKph)
        assertEquals(350f, snap.camera.distM, 0.5f)
        assertEquals(100, snap.roadLimitKph)
    }

    @Test
    fun parseNaverCityLeftTurnAndSchoolZone() {
        val snap = NaverNaviParser.parse(
            texts = listOf(
                "1.2km 앞 테헤란로 좌회전",
                "어린이보호구역 30km/h 120m",
                "1시간 15분 남음",
            ),
            nowMs = 20_000L,
        )
        assertNotNull(snap)
        assertEquals("left", snap!!.turnType)
        assertEquals(1200f, snap.distToTurnM, 1f)
        assertEquals(75 * 60, snap.etaSec)
        assertTrue(snap.camera.active)
        assertEquals("school_zone", snap.camera.type)
        assertEquals(30, snap.camera.limitKph)
        assertEquals(120f, snap.camera.distM, 0.5f)
    }

    @Test
    fun ignoreNonNavigationNotification() {
        val snap = NaverNaviParser.parse(
            texts = listOf("네이버 지도", "주변 맛집 리뷰를 작성해 보세요"),
            nowMs = 10_000L,
        )
        assertNull(snap)
    }

    @Test
    fun carrotNaviExternalMonitorAlwaysTakesFirstPriority() {
        val k8Frame = HudTelemetryFrame(
            navi = NaviState(
                active = true,
                source = "carrot_navi",
                turnType = "exit_right",
                distToTurnM = 280f,
                tbtText = "문학IC 우측 진출",
                roadLimitKph = 80,
                laneGuidance = LaneGuidanceState(
                    present = true,
                    count = 4,
                    currentLane = 2,
                    available = listOf(3, 4),
                    distanceM = 280,
                ),
            )
        )
        val naverNotif = NaverNaviParser.parse(
            texts = listOf("500m 앞 좌회전", "과속단속 60km/h 100m"),
            nowMs = 50_000L,
        )!!

        val fused = NavigationFusionEngine.fuse(
            frame = k8Frame,
            naver = naverNotif,
            enableNotificationFallback = true,
            nowMs = 50_500L,
        )
        // Structured k8 carrotNavi wins without being overwritten by notification text
        assertEquals("carrot_navi", fused.navi.source)
        assertEquals("exit_right", fused.navi.turnType)
        assertEquals(280f, fused.navi.distToTurnM, 0.1f)
        assertEquals(listOf(3, 4), fused.navi.laneGuidance.available)
    }

    @Test
    fun notificationFallbackFusesWhenCarrotNaviAbsentAndPicksCloserCamera() {
        val carrotManFrame = HudTelemetryFrame(
            navi = NaviState(
                active = true,
                source = "carrotman",
                turnType = "straight",
                distToTurnM = 0f,
                roadLimitKph = 100,
                camera = SpeedCameraState(active = true, type = "speed", limitKph = 100, distM = 600f, label = "당근 100"),
            )
        )
        val naverNotif = NaverNaviParser.parse(
            texts = listOf("320m 앞 판교IC 우측 진출", "과속단속 80km/h 220m 앞"),
            nowMs = 50_000L,
        )!!

        val fused = NavigationFusionEngine.fuse(
            frame = carrotManFrame,
            naver = naverNotif,
            enableNotificationFallback = true,
            nowMs = 51_000L,
        )
        assertEquals("fused", fused.navi.source)
        assertEquals("exit_right", fused.navi.turnType)
        assertEquals(320f, fused.navi.distToTurnM, 0.5f)
        // Closer camera (220m from Naver vs 600m from CarrotMan) is selected
        assertEquals(220f, fused.navi.camera.distM, 0.5f)
        assertEquals(80, fused.navi.camera.limitKph)

        // When stale (> 3.5s), falls back cleanly to CarrotMan
        val stale = NavigationFusionEngine.fuse(
            frame = carrotManFrame,
            naver = naverNotif,
            enableNotificationFallback = true,
            nowMs = 55_000L,
        )
        assertEquals("carrotman", stale.navi.source)
        assertEquals(600f, stale.navi.camera.distM, 0.5f)

        // When fallback toggle is disabled, keeps CarrotMan untouched
        val disabled = NavigationFusionEngine.fuse(
            frame = carrotManFrame,
            naver = naverNotif,
            enableNotificationFallback = false,
            nowMs = 51_000L,
        )
        assertEquals("carrotman", disabled.navi.source)
    }

    @Test
    fun backwardsCompatibleJsonDeserialization() {
        val legacyJson = """{"v":1,"seq":1,"tsMs":1000,"source":"k8_bridge","navi":{"active":true,"source":"carrotman","turnType":"exit_right","distToTurnM":120.0,"roadLimitKph":60}}"""
        val frame = json.decodeFromString<HudTelemetryFrame>(legacyJson)
        assertEquals("exit_right", frame.navi.turnType)
        assertFalse(frame.navi.laneGuidance.present)
        assertFalse(frame.navi.trafficSignal.visible)
    }
}
