package com.carrothud.app.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HudLayoutMetricsTest {

    @Test
    fun selectsCompactModeAndScalesProportionallyAcrossDpis() {
        // High-DPI smartphone 33% App Pair split (~320x380dp)
        val phoneSplit = HudLayoutMetrics.fromConstraints(320.dp, 380.dp)
        assertEquals(HudLayoutMode.COMPACT, phoneSplit.mode)
        assertFalse(phoneSplit.showVerticalAccel)
        assertFalse(phoneSplit.showCenterLogo)
        assertTrue(phoneSplit.speedDialSize in 56.dp..80.dp)

        // Low-DPI (128dpi) Android Auto DHU 33% App Pair split (~525x625dp)
        val dhuSplit = HudLayoutMetrics.fromConstraints(525.dp, 625.dp)
        assertEquals(HudLayoutMode.COMPACT, dhuSplit.mode)
        assertTrue("DHU 128dpi split dial should scale up proportionally", dhuSplit.speedDialSize >= 95.dp)

        // Native QHD+ at 128dpi (4000x1800dp) must NOT stay capped at ant-sized 148dp!
        val qhd128 = HudLayoutMetrics.fromConstraints(4000.dp, 1800.dp)
        assertEquals(HudLayoutMode.WIDE, qhd128.mode)
        assertTrue("QHD+ 128dpi dial should scale proportionally", qhd128.speedDialSize >= 300.dp)

        // User scale multiplier works cleanly
        val scaledUp = HudLayoutMetrics.fromConstraints(525.dp, 625.dp, userScaleMultiplier = 1.25f)
        assertTrue(scaledUp.scale > dhuSplit.scale)

        // Portrait phone (~384x853dp)
        val portrait = HudLayoutMetrics.fromConstraints(384.dp, 853.dp)
        assertEquals(HudLayoutMode.COMPACT, portrait.mode)
    }

    @Test
    fun selectsMediumModeForHalfSplitLandscape() {
        val half = HudLayoutMetrics.fromConstraints(560.dp, 384.dp)
        assertEquals(HudLayoutMode.MEDIUM, half.mode)
        assertTrue(half.tbtCardWidth in 190.dp..250.dp)
        assertFalse(half.showCenterLogo)
    }

    @Test
    fun selectsWideModeForFullscreenHeadunitAndPhone() {
        val dhuWide = HudLayoutMetrics.fromConstraints(1600.dp, 625.dp)
        assertEquals(HudLayoutMode.WIDE, dhuWide.mode)
        assertTrue(dhuWide.showVerticalAccel)
        assertTrue(dhuWide.showCenterLogo)

        val phoneWide = HudLayoutMetrics.fromConstraints(853.dp, 384.dp)
        assertEquals(HudLayoutMode.WIDE, phoneWide.mode)
        assertTrue(phoneWide.showVerticalAccel)
    }
}
