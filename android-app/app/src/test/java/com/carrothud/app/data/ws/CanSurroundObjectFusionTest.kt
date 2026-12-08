package com.carrothud.app.data.ws

import com.carrothud.app.data.model.EgoState
import com.carrothud.app.data.model.HudTelemetryFrame
import com.carrothud.app.data.model.TrackedObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CanSurroundObjectFusionTest {

    @Test
    fun decodesRealPycapnpK8StockDisplayIconsFixture() {
        val stream = javaClass.classLoader!!.getResourceAsStream("k8_raw_carstate_icons.capnp.bin")
        assertNotNull("k8_raw_carstate_icons.capnp.bin fixture missing", stream)
        val bytes = stream!!.readBytes()

        val decoded = RawCarStateCanClient.decodeEventCarState(bytes, nowMs = 60_000L)
        assertNotNull("Pure-Kotlin Cap'n Proto decoder failed on stockDisplayIcons fixture", decoded)
        decoded!!

        assertEquals(1234567880000L, decoded.stockDisplayIconMonoTime)
        assertEquals(15, decoded.stockDisplayIconAgeMs)
        assertEquals(6, decoded.stockDisplayIcons.size)

        // Zone 0 (FF): truck at +24.5m, lateral +0.2m right -> yRel = -0.2m
        val z0 = decoded.stockDisplayIcons[0]
        assertEquals(0, z0.zone)
        assertEquals("truck", z0.kind)
        assertEquals(24.5f, z0.dRel, 0.02f)
        assertEquals(-0.2f, z0.yRel, 0.02f)

        // Zone 1 (FF_ALT): cone at +18.0m, 7-bit two's complement lateral 11.6 -> -1.2m right -> yRel = +1.2m left
        val z1 = decoded.stockDisplayIcons[1]
        assertEquals(1, z1.zone)
        assertEquals("cone", z1.kind)
        assertEquals(18.0f, z1.dRel, 0.02f)
        assertEquals(1.2f, z1.yRel, 0.02f)

        // Zone 2 (LF): motorcycle at +14.0m, +3.1m left
        val z2 = decoded.stockDisplayIcons[2]
        assertEquals(2, z2.zone)
        assertEquals("motorcycle", z2.kind)
        assertEquals(14.0f, z2.dRel, 0.02f)
        assertEquals(3.1f, z2.yRel, 0.02f)

        // Zone 3 (RF): bicycle at +9.5m, -2.9m right
        val z3 = decoded.stockDisplayIcons[3]
        assertEquals(3, z3.zone)
        assertEquals("bicycle", z3.kind)
        assertEquals(9.5f, z3.dRel, 0.02f)
        assertEquals(-2.9f, z3.yRel, 0.02f)

        // Zone 4 (LR): car behind ego at -6.2m, +3.2m left
        val z4 = decoded.stockDisplayIcons[4]
        assertEquals(4, z4.zone)
        assertEquals("car", z4.kind)
        assertTrue(z4.isRear)
        assertEquals(-6.2f, z4.dRel, 0.02f)
        assertEquals(3.2f, z4.yRel, 0.02f)

        // Zone 5 (RR): truck behind ego at -8.5m, -3.3m right
        val z5 = decoded.stockDisplayIcons[5]
        assertEquals(5, z5.zone)
        assertEquals("truck", z5.kind)
        assertTrue(z5.isRear)
        assertEquals(-8.5f, z5.dRel, 0.02f)
        assertEquals(-3.3f, z5.yRel, 0.02f)
    }

    @Test
    fun fusesCanObjectTypesAndSynthesizesRearSideVehicles() {
        val fusion = CanSurroundObjectFusion()
        val now = 10_000L

        val base = HudTelemetryFrame(
            ego = EgoState(vEgoKph = 72f, vEgoMs = 20f, leftLaneLine = 10, rightLaneLine = 10),
            objects = listOf(
                TrackedObject(id = 42, role = "lead1", kind = "car", source = "frontRadar", dRel = 25.0f, yRel = -0.1f, vAbsKph = 68f),
                TrackedObject(id = 77, role = "left_lead", kind = "car", source = "corner235", dRel = 14.5f, yRel = 3.2f, vAbsKph = 78f),
            ),
        )
        val rawCan = RawCanCarStateSnapshot(
            updatedAtMs = now - 30L,
            stockDisplayIconMonoTime = 999_000L,
            stockDisplayIconAgeMs = 20,
            stockDisplayIcons = listOf(
                RawCarStateCanClient.buildDecodedStockIcon(zone = 0, code = 5, kindEnum = 2, forwardDm = 245, lateralDm = 1),   // truck -> matches lead1 (42)
                RawCarStateCanClient.buildDecodedStockIcon(zone = 2, code = 12, kindEnum = 5, forwardDm = 140, lateralDm = 31), // motorcycle -> matches left_lead (77)
                RawCarStateCanClient.buildDecodedStockIcon(zone = 4, code = 4, kindEnum = 1, forwardDm = 55, lateralDm = 32),   // unmatched LR car -> synth 504
                RawCarStateCanClient.buildDecodedStockIcon(zone = 5, code = 5, kindEnum = 2, forwardDm = 82, lateralDm = 33),   // unmatched RR truck -> synth 505
            ),
        )

        val fused = fusion.fuse(base, rawCan, nowMs = now)
        val lead1 = fused.objects.firstOrNull { it.id == 42 }
        val leftLead = fused.objects.firstOrNull { it.id == 77 }
        val leftRear = fused.objects.firstOrNull { it.role == "left_rear" }
        val rightRear = fused.objects.firstOrNull { it.role == "right_rear" }

        assertEquals("truck", lead1?.kind)
        assertEquals("motorcycle", leftLead?.kind)
        assertNotNull("Expected synthesized left_rear vehicle from CAN zone 4", leftRear)
        assertNotNull("Expected synthesized right_rear vehicle from CAN zone 5", rightRear)
        assertEquals("car", leftRear!!.kind)
        assertEquals(-5.5f, leftRear.dRel, 0.05f)
        assertEquals("truck", rightRear!!.kind)
        assertEquals(-8.2f, rightRear.dRel, 0.05f)
    }

    @Test
    fun strictlyLocksVehicleShapeUntilDisappearanceAndUnlocksAfterGrace() {
        val fusion = CanSurroundObjectFusion()
        val leadBase = HudTelemetryFrame(
            ego = EgoState(vEgoKph = 60f, vEgoMs = 16.7f),
            objects = listOf(
                TrackedObject(id = 42, role = "lead1", kind = "car", source = "frontRadar", dRel = 22.0f, yRel = 0f, vAbsKph = 58f),
            ),
        )
        fun canWithFrontKind(t: Long, kindEnum: Int) = RawCanCarStateSnapshot(
            updatedAtMs = t - 20L,
            stockDisplayIconMonoTime = 1_000L + t,
            stockDisplayIconAgeMs = 15,
            stockDisplayIcons = listOf(
                RawCarStateCanClient.buildDecodedStockIcon(zone = 0, code = 5, kindEnum = kindEnum, forwardDm = 220, lateralDm = 0),
            ),
        )

        // Frame 1 (t=1000): CAN classifies track 42 as TRUCK -> locks as "truck"
        val f1 = fusion.fuse(leadBase, canWithFrontKind(1_000L, kindEnum = 2), nowMs = 1_000L)
        assertEquals("truck", f1.objects.first().kind)

        // Frame 2 (t=1200): CAN flickers to CAR -> MUST stay locked as "truck"!
        val f2 = fusion.fuse(leadBase, canWithFrontKind(1_200L, kindEnum = 1), nowMs = 1_200L)
        assertEquals("truck", f2.objects.first().kind)

        // Frame 3 (t=1400): CAN flickers to MOTORCYCLE -> MUST stay locked as "truck"!
        val f3 = fusion.fuse(leadBase, canWithFrontKind(1_400L, kindEnum = 5), nowMs = 1_400L)
        assertEquals("truck", f3.objects.first().kind)

        // Frame 4 (t=1800): CAN drops out completely -> MUST stay locked as "truck"!
        val f4 = fusion.fuse(leadBase, RawCanCarStateSnapshot(), nowMs = 1_800L)
        assertEquals("truck", f4.objects.first().kind)

        // Track 42 briefly disappears for 800ms (< 2000ms grace), then reappears with CAN saying CAR -> STILL "truck"!
        val emptyFrame = leadBase.copy(objects = emptyList())
        fusion.fuse(emptyFrame, RawCanCarStateSnapshot(), nowMs = 2_200L)
        val f5 = fusion.fuse(leadBase, canWithFrontKind(2_600L, kindEnum = 1), nowMs = 2_600L)
        assertEquals("truck", f5.objects.first().kind)

        // Track 42 completely disappears for 2.2 seconds (>= 2000ms grace)
        fusion.fuse(emptyFrame, RawCanCarStateSnapshot(), nowMs = 4_850L)

        // Brand-new vehicle reusing ID 42 arrives as MOTORCYCLE -> now acquires fresh "motorcycle" lock!
        val f6 = fusion.fuse(leadBase, canWithFrontKind(4_900L, kindEnum = 5), nowMs = 4_900L)
        assertEquals("motorcycle", f6.objects.first().kind)
    }

    @Test
    fun inheritsLockedShapeAcrossCanToRadarIdHandoff() {
        val fusion = CanSurroundObjectFusion()
        val ego = EgoState(vEgoKph = 80f, vEgoMs = 22.2f)

        // t=1000: Right-rear truck first seen only via CAN zone 5 (synthetic ID 505)
        val canRearTruck = RawCanCarStateSnapshot(
            updatedAtMs = 980L,
            stockDisplayIconMonoTime = 555L,
            stockDisplayIconAgeMs = 10,
            stockDisplayIcons = listOf(
                RawCarStateCanClient.buildDecodedStockIcon(zone = 5, code = 5, kindEnum = 2, forwardDm = 65, lateralDm = 32),
            ),
        )
        val f1 = fusion.fuse(HudTelemetryFrame(ego = ego), canRearTruck, nowMs = 1_000L)
        assertEquals("truck", f1.objects.first { it.role == "right_rear" }.kind)

        // t=1150: Corner radar picks up the same truck as track ID 88, while CAN briefly flickers to CAR!
        val canFlickerCar = RawCanCarStateSnapshot(
            updatedAtMs = 1_130L,
            stockDisplayIconMonoTime = 666L,
            stockDisplayIconAgeMs = 10,
            stockDisplayIcons = listOf(
                RawCarStateCanClient.buildDecodedStockIcon(zone = 5, code = 4, kindEnum = 1, forwardDm = 60, lateralDm = 32),
            ),
        )
        val radarFrame = HudTelemetryFrame(
            ego = ego,
            objects = listOf(
                TrackedObject(id = 88, role = "right_rear", kind = "car", source = "corner235", dRel = -6.0f, yRel = -3.2f, vAbsKph = 84f),
            ),
        )
        val f2 = fusion.fuse(radarFrame, canFlickerCar, nowMs = 1_150L)
        assertEquals("truck", f2.objects.first { it.id == 88 }.kind)
    }

    @Test
    fun synthesizesBsmFallbackAndRespectsYellowCenterLine() {
        val fusion = CanSurroundObjectFusion()
        // Yellow center line on left (code 21) -> suppress left blindspot car, show right blindspot car!
        val frame = HudTelemetryFrame(
            ego = EgoState(
                vEgoKph = 65f,
                vEgoMs = 18f,
                leftLaneLine = 21,
                rightLaneLine = 10,
                leftBlindspot = true,
                rightBlindspot = true,
            ),
        )
        val fused = fusion.fuse(frame, RawCanCarStateSnapshot(), nowMs = 5_000L)
        assertNull("Yellow center line must block left-side synthesized object", fused.objects.firstOrNull { it.role == "left_rear" })
        val rightBsm = fused.objects.firstOrNull { it.role == "right_rear" }
        assertNotNull("Right blindspot fallback car should be synthesized", rightBsm)
        assertEquals(CanSurroundObjectFusion.SOURCE_CAN_BSM, rightBsm!!.source)
        assertTrue(rightBsm.dRel < 0f && rightBsm.yRel < -2f)
    }
}
