package com.carrothud.app.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class HudLayoutMode {
    /** Narrow split-screen (30~50% App Pair, Android Auto split, square, or portrait pane) */
    COMPACT,
    /** 4:3 / 16:10 / 60% split or compact headunit */
    MEDIUM,
    /** Wide / ultrawide landscape phone, tablet, or full car headunit (aspect >= 1.70) */
    WIDE,
}

/**
 * Fully DPI-independent responsive HUD layout metrics computed directly from live `maxWidth` & `maxHeight`.
 * Uses NO arbitrary small upper caps so visual proportions remain identical from:
 *   - 320x380dp (high-DPI smartphone 33% split)
 *   - 550x625dp (128dpi Android Auto DHU 33% split)
 *   - 1600x625dp (128dpi Android Auto DHU fullscreen)
 *   - 4000x1800dp (128dpi native QHD+ phone fullscreen!)
 */
data class HudLayoutMetrics(
    val mode: HudLayoutMode,
    val widthDp: Dp,
    val heightDp: Dp,
    val scale: Float,
    val statusBarHeight: Dp,
    val edgePad: Dp,
    val tbtCardWidth: Dp,
    val speedDialSize: Dp,
    val badgeCircleSize: Dp,
    val fabSize: Dp,
    val showVerticalAccel: Boolean,
    val showCenterLogo: Boolean,
    val showFooterWatermark: Boolean,
) {
    fun sp(base: Float): TextUnit = (base * scale).coerceAtLeast(9f).sp
    fun dp(base: Float): Dp = (base * scale).dp

    companion object {
        fun fromConstraints(
            maxWidth: Dp,
            maxHeight: Dp,
            userScaleMultiplier: Float = 1.0f,
        ): HudLayoutMetrics {
            val w = maxWidth.value.coerceAtLeast(180f)
            val h = maxHeight.value.coerceAtLeast(180f)
            val aspect = w / h
            val uMul = userScaleMultiplier.coerceIn(0.70f, 1.35f)

            val mode = when {
                aspect < 1.25f || w < 460f -> HudLayoutMode.COMPACT
                aspect < 1.70f || w < 700f || h < 340f -> HudLayoutMode.MEDIUM
                else -> HudLayoutMode.WIDE
            }

            return when (mode) {
                HudLayoutMode.COMPACT -> {
                    // Bound by BOTH width & height so short/squat App-Pair panes NEVER clip top/bottom!
                    val s = (minOf(w / 410f, h / 480f) * uMul).coerceIn(0.65f, 5.0f)
                    HudLayoutMetrics(
                        mode = HudLayoutMode.COMPACT,
                        widthDp = maxWidth,
                        heightDp = maxHeight,
                        scale = s,
                        statusBarHeight = (32f * s).dp,
                        edgePad = (9f * s).dp,
                        tbtCardWidth = (w - 18f * s).coerceAtLeast(180f).dp,
                        speedDialSize = (78f * s).coerceAtMost(h * 0.22f).dp,
                        badgeCircleSize = (36f * s).coerceAtMost(h * 0.11f).dp,
                        fabSize = (32f * s).coerceAtMost(h * 0.10f).dp,
                        showVerticalAccel = false,
                        showCenterLogo = false,
                        showFooterWatermark = false,
                    )
                }
                HudLayoutMode.MEDIUM -> {
                    val s = (minOf(w / 720f, h / 430f) * uMul).coerceIn(0.70f, 5.0f)
                    HudLayoutMetrics(
                        mode = HudLayoutMode.MEDIUM,
                        widthDp = maxWidth,
                        heightDp = maxHeight,
                        scale = s,
                        statusBarHeight = (36f * s).dp,
                        edgePad = (13f * s).dp,
                        tbtCardWidth = (w * 0.36f).coerceIn(190f, w * 0.42f).dp,
                        speedDialSize = (92f * s).coerceAtMost(h * 0.26f).dp,
                        badgeCircleSize = (38f * s).coerceAtMost(h * 0.12f).dp,
                        fabSize = (36f * s).dp,
                        showVerticalAccel = aspect >= 1.40f && h >= 340f,
                        showCenterLogo = aspect >= 1.50f && w >= 600f,
                        showFooterWatermark = h >= 340f,
                    )
                }
                HudLayoutMode.WIDE -> {
                    val s = (minOf(w / 920f, h / 480f) * uMul).coerceIn(0.80f, 5.0f)
                    HudLayoutMetrics(
                        mode = HudLayoutMode.WIDE,
                        widthDp = maxWidth,
                        heightDp = maxHeight,
                        scale = s,
                        statusBarHeight = (36f * s).dp,
                        edgePad = (15f * s).dp,
                        tbtCardWidth = (268f * s).coerceAtMost(w * 0.34f).dp,
                        speedDialSize = (100f * s).coerceAtMost(h * 0.26f).dp,
                        badgeCircleSize = (41f * s).coerceAtMost(h * 0.12f).dp,
                        fabSize = (37f * s).dp,
                        showVerticalAccel = true,
                        showCenterLogo = true,
                        showFooterWatermark = true,
                    )
                }
            }
        }
    }
}
