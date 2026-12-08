package com.carrothud.app.gl

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.carrothud.app.data.interp.InterpolatedObject
import com.carrothud.app.data.interp.RenderSceneSnapshot
import com.carrothud.app.data.interp.TelemetryInterpolator
import com.carrothud.app.data.model.LaneLineData
import com.carrothud.app.data.model.ModelGeometry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

data class ProjectedObjectLabel(
    val id: Int,
    val role: String,
    val kind: String,
    val dRel: Float,
    val vAbsKph: Float,
    val vRel: Float,
    val normX: Float, // 0..1 left-to-right
    val normY: Float, // 0..1 top-to-bottom
    val isWarning: Boolean,
    val isPrimary: Boolean,
    val alpha: Float,
)

enum class CameraPreset {
    STANDARD_FSD,
    HIGH_BIRDEYE,
}

/**
 * High-performance OpenGL ES 3.0 Bird's-Eye View 3D renderer (60fps, zero per-frame allocations).
 * Coordinate mapping from HUD JSON v1 (+X forward, +Y left):
 *   x_gl = -y_car (+right), y_gl = z_car (+up), z_gl = -x_car (-forward)
 */
class BirdEyeGlRenderer(
    private val interpolator: TelemetryInterpolator,
    private val onLabelsProjected: (List<ProjectedObjectLabel>) -> Unit,
) : GLSurfaceView.Renderer {

    private var shader: ShaderProgram? = null
    private val projMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)
    private val tmpVec4 = FloatArray(4)
    private val tmpOut4 = FloatArray(4)

    @Volatile var cameraPreset: CameraPreset = CameraPreset.STANDARD_FSD
    private var viewportW = 1280
    private var viewportH = 720
    private var lastLabelPushNs = 0L

    // Pre-allocated dynamic batch buffers (7 floats/vertex: x, y, z, r, g, b, a)
    private val triFloats = FloatArray(MAX_VERTS * FLOATS_PER_VERT)
    private var triVertCount = 0
    private val triBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(triFloats.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    private val lineFloats = FloatArray(MAX_LINE_VERTS * FLOATS_PER_VERT)
    private var lineVertCount = 0
    private val lineBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(lineFloats.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.051f, 0.063f, 0.086f, 1.0f) // #0D1016 matte asphalt
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        shader = ShaderProgram()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportW = width.coerceAtLeast(1)
        viewportH = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, viewportW, viewportH)
        val aspect = viewportW.toFloat() / viewportH.toFloat()
        // Widen vertical FOV gently on narrow/square/portrait split-screens so all 3 lanes stay in frame!
        val narrowT = ((1.45f - aspect) / 0.85f).coerceIn(0f, 1f)
        val adaptiveFovY = 50f + narrowT * 18f
        Matrix.perspectiveM(projMatrix, 0, adaptiveFovY, aspect, 0.5f, 210f)
    }

    override fun onDrawFrame(gl: GL10?) {
        val prog = shader ?: return
        val nowNs = System.nanoTime()
        val snap = interpolator.sample(nowNs)

        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        val aspect = viewportW.toFloat() / viewportH.toFloat().coerceAtLeast(1f)
        val narrowT = ((1.45f - aspect) / 0.85f).coerceIn(0f, 1f)

        // Update camera view (adapts distance & framing smoothly for narrow split-screen vs wide fullscreen,
        // pulling gently back enough so rear-side blindspot vehicles sit cleanly inside the 3D viewport)
        when (cameraPreset) {
            CameraPreset.STANDARD_FSD -> {
                Matrix.setLookAtM(
                    viewMatrix, 0,
                    0f, 13.4f + narrowT * 2.6f, 21.8f + narrowT * 5.2f,
                    0f, 0.0f, -9.5f - narrowT * 2.5f,
                    0f, 1f, 0f,
                )
            }
            CameraPreset.HIGH_BIRDEYE -> {
                Matrix.setLookAtM(
                    viewMatrix, 0,
                    0f, 23.0f + narrowT * 4.0f, 25.0f + narrowT * 6.0f,
                    0f, 0.0f, -11.0f - narrowT * 2.0f,
                    0f, 1f, 0f,
                )
            }
        }
        Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, viewMatrix, 0)
        prog.use(mvpMatrix, fogStart = 72f, fogEnd = 195f)

        // ── PASS 1: Same-direction asphalt + navi lane route + real GPS polyline + road markings + FSD path ──
        triVertCount = 0
        lineVertCount = 0

        drawRoadSurface(snap)
        drawNaviRouteOnLane(snap)
        drawGpsRoutePolyline3D(snap)
        drawRoadEdges(snap.frame.model)
        drawLanes(snap)
        drawFsdPathRibbon(snap)
        drawNavFloorArrow(snap)
        flushBatches(depthWrite = false)

        // ── PASS 2: Headlight beams + subtle lead ground accents (depth write OFF) ──
        val visibleObjs = snap.objects
            .filter { !isOppositeDirectionOrOutside(it, snap) }
            .sortedByDescending { it.obj.dRel }

        triVertCount = 0
        lineVertCount = 0
        drawEgoHeadlightBeams(snap)
        for (item in visibleObjs) {
            drawLeadFloorAccent(item, snap)
        }
        flushBatches(depthWrite = false)

        // ── PASS 3: Solid 3D Vehicle Bodies (clean silhouettes, NO wireframe cubes) ──
        triVertCount = 0
        lineVertCount = 0
        drawEgoVehicle(snap)
        for (item in visibleObjs) {
            drawSurroundingVehicleBody(item)
        }
        flushBatches(depthWrite = true)

        // ── Project ego-lane lead1 & lead2 anchors to 2D screen coordinates (~25Hz) ──
        if ((nowNs - lastLabelPushNs) >= 40_000_000L) {
            lastLabelPushNs = nowNs
            projectLabels(visibleObjs, snap)
        }
    }

    private fun isYellowCenterLeft(m: ModelGeometry): Boolean {
        return m.lanes.size >= 2 && m.lanes[1].style.startsWith("yellow")
    }

    private fun isYellowCurbRight(m: ModelGeometry): Boolean {
        return m.lanes.size >= 3 && m.lanes[2].style.startsWith("yellow")
    }

    /** Leftmost Y boundary (+Y = left) of our same-direction carriageway — excludes oncoming side. */
    private fun sameDirLeftLimitY(m: ModelGeometry, d: Float): Float {
        val xs = m.x
        if (xs.size < 2) return 5.2f
        val leftLane = m.lanes.getOrNull(1)
        val farLeftLane = m.lanes.getOrNull(0)
        val leftEdge = m.roadEdges.getOrNull(0)

        if (isYellowCenterLeft(m) && leftLane != null && leftLane.y.size == xs.size) {
            // Yellow center divider on our left: stop strictly at the divider (no oncoming lanes!)
            return sampleCurve(xs, leftLane.y, d) + 0.15f
        }
        val baseLeft = when {
            farLeftLane != null && farLeftLane.prob >= 0.16f && farLeftLane.y.size == xs.size ->
                sampleCurve(xs, farLeftLane.y, d) + 0.45f
            leftLane != null && leftLane.y.size == xs.size ->
                sampleCurve(xs, leftLane.y, d) + 3.4f
            else -> 5.2f
        }
        val edgeY = if (leftEdge != null && leftEdge.y.size == xs.size) sampleCurve(xs, leftEdge.y, d) else baseLeft
        val pathY = if (m.pathY.size == xs.size) sampleCurve(xs, m.pathY, d) else 0f
        return min(min(baseLeft, edgeY), pathY + 5.6f)
    }

    private fun sameDirRightLimitY(m: ModelGeometry, d: Float): Float {
        val xs = m.x
        if (xs.size < 2) return -5.5f
        val rightLane = m.lanes.getOrNull(2)
        val farRightLane = m.lanes.getOrNull(3)
        val rightEdge = m.roadEdges.getOrNull(1)

        if (isYellowCurbRight(m) && rightLane != null && rightLane.y.size == xs.size) {
            // Yellow curb no-parking line on our right: stop road surface cleanly at curb!
            return sampleCurve(xs, rightLane.y, d) - 0.18f
        }
        val baseRight = when {
            farRightLane != null && farRightLane.prob >= 0.16f && farRightLane.y.size == xs.size ->
                sampleCurve(xs, farRightLane.y, d) - 0.55f
            rightLane != null && rightLane.y.size == xs.size ->
                sampleCurve(xs, rightLane.y, d) - 0.9f
            else -> -5.5f
        }
        val edgeY = if (rightEdge != null && rightEdge.y.size == xs.size) sampleCurve(xs, rightEdge.y, d) else baseRight
        val pathY = if (m.pathY.size == xs.size) sampleCurve(xs, m.pathY, d) else 0f
        // Right side is negative Y -> max(baseRight, edgeY) clamps inside the curb/road edge!
        return kotlin.math.max(kotlin.math.max(baseRight, edgeY), pathY - 6.8f)
    }

    private fun isOppositeDirectionOrOutside(item: InterpolatedObject, snap: RenderSceneSnapshot): Boolean {
        val o = item.obj
        if (o.role == "lead1" || o.role == "lead2") return false
        val isCanSynthesized = o.source == "can_stock_icon" || o.source == "can_bsm"
        val vEgo = snap.frame.ego.vEgoMs
        // Filter oncoming radar traffic moving toward ego (CAN stock icons & BSM are already ego-direction OEM objects)
        if (!isCanSynthesized && vEgo > 5f && (o.vAbsKph < 8f || o.vRel < -vEgo * 1.15f)) return true
        val dSample = o.dRel.coerceAtLeast(0f)
        val leftLim = sameDirLeftLimitY(snap.frame.model, dSample)
        val rightLim = sameDirRightLimitY(snap.frame.model, dSample)
        val margin = if (isCanSynthesized) 0.85f else 0.35f
        if (o.yRel > leftLim + margin) return true
        if (o.yRel < rightLim - margin) return true
        return false
    }

    private fun drawRoadSurface(snap: RenderSceneSnapshot) {
        val m = snap.frame.model
        val xs = m.x
        if (xs.size >= 2) {
            // Extend asphalt seamlessly behind ego car (-22m..0m) so rear-side vehicles sit cleanly on road
            val xlBack = -sameDirLeftLimitY(m, 0f)
            val xrBack = -sameDirRightLimitY(m, 0f)
            addQuad(
                xlBack, 0f, 22f, xrBack, 0f, 22f, xrBack, 0f, 0f, xlBack, 0f, 0f,
                0.078f, 0.098f, 0.133f, 0.96f,
            )
            for (i in 0 until xs.size - 1) {
                val d0 = xs[i]
                val d1 = xs[i + 1]
                val xl0 = -sameDirLeftLimitY(m, d0)
                val xr0 = -sameDirRightLimitY(m, d0)
                val xl1 = -sameDirLeftLimitY(m, d1)
                val xr1 = -sameDirRightLimitY(m, d1)
                addQuad(
                    xl0, 0f, -d0, xr0, 0f, -d0, xr1, 0f, -d1, xl1, 0f, -d1,
                    0.078f, 0.098f, 0.133f, 0.96f, // sleek #141922 same-direction asphalt slab
                )
            }
        } else {
            addQuad(-5.5f, 0f, 22f, 5.5f, 0f, 22f, 5.5f, 0f, -100f, -5.5f, 0f, -100f, 0.078f, 0.098f, 0.133f, 0.96f)
        }

        // Subtle scrolling speed tick marks clamped strictly to same-direction asphalt (faded when parked)
        val tickAlpha = 0.045f + 0.095f * (snap.frame.ego.vEgoKph / 40f).coerceIn(0f, 1f)
        val spacing = 10f
        val offset = snap.roadScrollM % spacing
        var d = -offset
        while (d < 92f) {
            if (d > -8f) {
                val dc = d.coerceAtLeast(0f)
                val xl = -sameDirLeftLimitY(m, dc)
                val xr = -sameDirRightLimitY(m, dc)
                addLine(xl, 0.015f, -d, xr, 0.015f, -d, 0.22f, 0.27f, 0.35f, tickAlpha)
            }
            d += spacing
        }
    }

    /** Paints the active navigation route carpet directly ON the guided driving lane(s). */
    private fun drawNaviRouteOnLane(snap: RenderSceneSnapshot) {
        val nav = snap.frame.navi
        if (!nav.active) return
        val m = snap.frame.model
        val xs = m.x
        if (xs.size < 2 || m.lanes.size < 3) return
        val l1 = m.lanes[1]
        val l2 = m.lanes[2]
        if (l1.y.size != xs.size || l2.y.size != xs.size) return

        val lg = nav.laneGuidance
        val rec = lg.recommendedLanes.ifEmpty { lg.available }
        val inRecommendedLane = lg.present && lg.currentLane in 1..lg.count && rec.contains(lg.currentLane)
        val lgSuggestRight = !inRecommendedLane && lg.present && lg.count >= 2 && rec.isNotEmpty() && (
            (lg.currentLane > 0 && rec.all { it > lg.currentLane }) ||
            (lg.currentLane <= 0 && rec.all { it == lg.count })
        )
        val lgSuggestLeft = !inRecommendedLane && lg.present && lg.count >= 2 && rec.isNotEmpty() && (
            (lg.currentLane > 0 && rec.all { it < lg.currentLane }) ||
            (lg.currentLane <= 0 && rec.all { it == 1 })
        )

        val isRightBranch = !inRecommendedLane && (lgSuggestRight || (nav.turnType in listOf("exit_right", "right", "slight_right") && nav.distToTurnM <= 650f && lg.currentLane <= 0))
        val isLeftBranch = !inRecommendedLane && (lgSuggestLeft || (nav.turnType in listOf("exit_left", "left", "slight_left", "uturn") && nav.distToTurnM <= 650f && lg.currentLane <= 0)) && !isYellowCenterLeft(m)
        val pulse = 0.86f + 0.14f * sin(snap.animTimeS * 3.5f)
        val margin = 0.24f

        for (i in 0 until xs.size - 1) {
            val d0 = xs[i]
            val d1 = xs[i + 1]
            if (d1 < 1.5f) continue
            val t0 = (d0 / 95f).coerceIn(0f, 1f)
            val t1 = (d1 / 95f).coerceIn(0f, 1f)

            // Ego lane route carpet (brighter cyan-emerald glow when CAN confirms already in recommended lane!)
            val baseAlpha = if (inRecommendedLane) 0.34f else 0.24f
            val a0 = (1f - t0) * baseAlpha * pulse
            val a1 = (1f - t1) * baseAlpha * pulse
            val egoFade0 = if (isRightBranch || isLeftBranch) (1f - ((d0 - 22f) / 36f).coerceIn(0f, 0.7f)) else 1f
            val egoFade1 = if (isRightBranch || isLeftBranch) (1f - ((d1 - 22f) / 36f).coerceIn(0f, 0.7f)) else 1f
            val r0 = if (inRecommendedLane) 0.10f else 0.09f
            val g0 = if (inRecommendedLane) 0.72f else 0.56f
            val b0 = if (inRecommendedLane) 0.96f else 0.98f
            val r1 = if (inRecommendedLane) 0.18f else 0.14f
            val g1 = if (inRecommendedLane) 0.88f else 0.76f
            addGradQuad(
                -(l1.y[i] - margin), 0.018f, -d0, r0, g0, b0, a0 * egoFade0,
                -(l2.y[i] + margin), 0.018f, -d0, r0, g0, b0, a0 * egoFade0,
                -(l2.y[i + 1] + margin), 0.018f, -d1, r1, g1, 1.0f, a1 * egoFade1,
                -(l1.y[i + 1] - margin), 0.018f, -d1, r1, g1, 1.0f, a1 * egoFade1,
            )

            // Target exit/turn lane route highlight painted directly on the adjacent target lane!
            if (isRightBranch && d1 >= 10f) {
                val rampIn0 = ((d0 - 10f) / 18f).coerceIn(0f, 1f)
                val rampIn1 = ((d1 - 10f) / 18f).coerceIn(0f, 1f)
                val farRight = m.lanes.getOrNull(3)
                val rOuter0 = if (farRight != null && farRight.prob >= 0.25f && farRight.y.size == xs.size) farRight.y[i] else l2.y[i] - 3.35f
                val rOuter1 = if (farRight != null && farRight.prob >= 0.25f && farRight.y.size == xs.size) farRight.y[i + 1] else l2.y[i + 1] - 3.35f
                val ra0 = (1f - t0) * 0.34f * rampIn0 * pulse
                val ra1 = (1f - t1) * 0.34f * rampIn1 * pulse
                addGradQuad(
                    -(l2.y[i] - margin), 0.020f, -d0, 0.12f, 0.68f, 1.0f, ra0,
                    -(rOuter0 + margin), 0.020f, -d0, 0.12f, 0.68f, 1.0f, ra0,
                    -(rOuter1 + margin), 0.020f, -d1, 0.18f, 0.86f, 1.0f, ra1,
                    -(l2.y[i + 1] - margin), 0.020f, -d1, 0.18f, 0.86f, 1.0f, ra1,
                )
            } else if (isLeftBranch && d1 >= 10f) {
                val rampIn0 = ((d0 - 10f) / 18f).coerceIn(0f, 1f)
                val rampIn1 = ((d1 - 10f) / 18f).coerceIn(0f, 1f)
                val farLeft = m.lanes.getOrNull(0)
                val lOuter0 = if (farLeft != null && farLeft.prob >= 0.25f && farLeft.y.size == xs.size) farLeft.y[i] else l1.y[i] + 3.35f
                val lOuter1 = if (farLeft != null && farLeft.prob >= 0.25f && farLeft.y.size == xs.size) farLeft.y[i + 1] else l1.y[i + 1] + 3.35f
                val la0 = (1f - t0) * 0.34f * rampIn0 * pulse
                val la1 = (1f - t1) * 0.34f * rampIn1 * pulse
                addGradQuad(
                    -(lOuter0 - margin), 0.020f, -d0, 0.12f, 0.68f, 1.0f, la0,
                    -(l1.y[i] + margin), 0.020f, -d0, 0.12f, 0.68f, 1.0f, la0,
                    -(l1.y[i + 1] + margin), 0.020f, -d1, 0.18f, 0.86f, 1.0f, la1,
                    -(lOuter1 - margin), 0.020f, -d1, 0.18f, 0.86f, 1.0f, la1,
                )
            }
        }
    }

    /**
     * Renders the REAL Naver Map GPS route polyline (`nav.routePath`) in 3D space ahead of the car!
     * Smoothly anchors near-car GPS jitter (`x < 14m`) to ego lane center, then faithfully traces
     * real upcoming curves, 90-degree turns, and highway off-ramps up to ~190m ahead.
     */
    private fun drawGpsRoutePolyline3D(snap: RenderSceneSnapshot) {
        val pts = snap.frame.navi.routePath
        if (pts.size < 2) return
        val m = snap.frame.model
        val hasModel = m.x.size >= 2 && m.pathY.size == m.x.size
        val pulse = 0.85f + 0.15f * sin(snap.animTimeS * 3.0f)

        // Convert HUD (+X fwd, +Y left) -> GL with smooth near-car anchoring onto model.pathY
        var curX = FloatArray(pts.size)
        var curZ = FloatArray(pts.size)
        for (i in pts.indices) {
            val d = pts[i].x
            val rawY = pts[i].y
            val anchorY = if (hasModel && d in 0f..95f) sampleCurve(m.x, m.pathY, d) else 0f
            val blend = ((d - 16f) / 42f).coerceIn(0f, 1f)
            val yCar = anchorY * (1f - blend) + rawY * blend
            curX[i] = -yCar
            curZ[i] = -d
        }

        // 2-pass Chaikin corner-cutting spline smoothing for silky-smooth curves without GPS kinks
        repeat(2) {
            val n = curX.size
            if (n >= 3) {
                val nxArr = FloatArray((n - 1) * 2 + 2)
                val nzArr = FloatArray((n - 1) * 2 + 2)
                nxArr[0] = curX[0]
                nzArr[0] = curZ[0]
                var k = 1
                for (i in 0 until n - 1) {
                    nxArr[k] = curX[i] * 0.75f + curX[i + 1] * 0.25f
                    nzArr[k] = curZ[i] * 0.75f + curZ[i + 1] * 0.25f
                    k++
                    nxArr[k] = curX[i] * 0.25f + curX[i + 1] * 0.75f
                    nzArr[k] = curZ[i] * 0.25f + curZ[i + 1] * 0.75f
                    k++
                }
                nxArr[k] = curX[n - 1]
                nzArr[k] = curZ[n - 1]
                curX = nxArr
                curZ = nzArr
            }
        }

        val count = curX.size
        if (count < 2) return
        // Compute continuous per-vertex mitered normals so quads join seamlessly with zero notches
        val vnx = FloatArray(count)
        val vnz = FloatArray(count)
        for (i in 0 until count) {
            val iPrev = (i - 1).coerceAtLeast(0)
            val iNext = (i + 1).coerceAtMost(count - 1)
            val tx = curX[iNext] - curX[iPrev]
            val tz = curZ[iNext] - curZ[iPrev]
            val len = kotlin.math.hypot(tx, tz).coerceAtLeast(1e-4f)
            vnx[i] = -tz / len
            vnz[i] = tx / len
        }

        val halfW = 0.72f
        val railW = 0.11f
        for (i in 0 until count - 1) {
            val d0 = (-curZ[i]).coerceAtLeast(0f)
            val d1 = (-curZ[i + 1]).coerceAtLeast(0f)
            if (d1 < 3.2f) continue
            val fade0 = (1f - (d0 / 195f)).coerceIn(0.10f, 1f) * pulse
            val fade1 = (1f - (d1 / 195f)).coerceIn(0.10f, 1f) * pulse

            val nx0 = vnx[i]; val nz0 = vnz[i]
            val nx1 = vnx[i + 1]; val nz1 = vnz[i + 1]

            // Smooth translucent Naver-Blue 3D route core following the real road & upcoming turn!
            addGradQuad(
                curX[i] - nx0 * halfW, 0.032f, curZ[i] - nz0 * halfW, 0.08f, 0.56f, 1.0f, 0.26f * fade0,
                curX[i] + nx0 * halfW, 0.032f, curZ[i] + nz0 * halfW, 0.08f, 0.56f, 1.0f, 0.26f * fade0,
                curX[i + 1] + nx1 * halfW, 0.032f, curZ[i + 1] + nz1 * halfW, 0.16f, 0.80f, 1.0f, 0.26f * fade1,
                curX[i + 1] - nx1 * halfW, 0.032f, curZ[i + 1] - nz1 * halfW, 0.16f, 0.80f, 1.0f, 0.26f * fade1,
            )

            // Seamless glowing edges along real GPS path
            for (side in floatArrayOf(-1f, 1f)) {
                val rIn = side * (halfW - railW)
                val rOut = side * halfW
                addGradQuad(
                    curX[i] + nx0 * rIn, 0.038f, curZ[i] + nz0 * rIn, 0.22f, 0.82f, 1.0f, 0.56f * fade0,
                    curX[i] + nx0 * rOut, 0.038f, curZ[i] + nz0 * rOut, 0.22f, 0.82f, 1.0f, 0.56f * fade0,
                    curX[i + 1] + nx1 * rOut, 0.038f, curZ[i + 1] + nz1 * rOut, 0.32f, 0.90f, 1.0f, 0.56f * fade1,
                    curX[i + 1] + nx1 * rIn, 0.038f, curZ[i + 1] + nz1 * rIn, 0.32f, 0.90f, 1.0f, 0.56f * fade1,
                )
            }
        }
    }

    private fun drawRoadEdges(m: ModelGeometry) {
        val xs = m.x
        if (xs.size < 2) return
        // Only render road edges belonging to our same-direction side (skip far-left oncoming edge!)
        m.roadEdges.forEachIndexed { idx, edge ->
            if (edge.y.size != xs.size) return@forEachIndexed
            if (idx == 0) {
                val leftLim0 = sameDirLeftLimitY(m, 0f)
                if (isYellowCenterLeft(m) || edge.y[0] > leftLim0 + 0.8f) return@forEachIndexed
            }
            drawPolylineRibbon(xs, edge.y, halfWidth = 0.11f, yHeight = 0.03f, 0.33f, 0.39f, 0.48f, 0.72f)
        }
    }

    private fun drawLanes(snap: RenderSceneSnapshot) {
        val m = snap.frame.model
        val xs = m.x
        if (xs.size < 2) return
        val latActive = snap.frame.control.latActive
        val blinkL = snap.frame.ego.leftBlinker
        val blinkR = snap.frame.ego.rightBlinker
        val blinkPulse = 0.55f + 0.45f * sin(snap.animTimeS * 8f)
        val hideFarLeftOncoming = isYellowCenterLeft(m)
        val hideFarRightCurb = isYellowCurbRight(m)

        m.lanes.forEachIndexed { idx, lane ->
            if (lane.y.size != xs.size || lane.prob < 0.12f) return@forEachIndexed
            // Never render opposite-direction lane across yellow center divider or sidewalk lane across yellow curb
            if (idx == 0 && hideFarLeftOncoming) return@forEachIndexed
            if (idx == 3 && hideFarRightCurb) return@forEachIndexed
            val isInnerLeft = idx == 1
            val isInnerRight = idx == 2
            val isEgoBorder = isInnerLeft || isInnerRight

            val (r, g, b, a) = when {
                isInnerLeft && blinkL -> QuadColor(0.18f, 0.78f, 1.0f, 0.95f * blinkPulse)
                isInnerRight && blinkR -> QuadColor(0.18f, 0.78f, 1.0f, 0.95f * blinkPulse)
                lane.style.startsWith("yellow") -> QuadColor(0.95f, 0.75f, 0.20f, 0.85f * lane.prob)
                lane.style.startsWith("blue") -> QuadColor(0.16f, 0.52f, 1.0f, 0.90f * lane.prob) // Korean bus-only lane!
                isEgoBorder && latActive -> QuadColor(0.16f, 0.62f, 1.0f, 0.92f) // cyan-blue active ego lane!
                else -> QuadColor(0.55f, 0.61f, 0.70f, 0.62f * lane.prob)
            }
            val halfW = if (isEgoBorder && latActive) 0.11f else 0.08f
            val isDashed = lane.style == "dashed" || lane.style == "yellow_dashed" || lane.style == "blue_dashed"
            if (isDashed) {
                drawDashedPolyline(xs, lane.y, snap.roadScrollM, halfW, 0.025f, r, g, b, a)
            } else {
                drawPolylineRibbon(xs, lane.y, halfW, 0.025f, r, g, b, a)
            }
        }
    }

    private fun drawFsdPathRibbon(snap: RenderSceneSnapshot) {
        val m = snap.frame.model
        val xs = m.x
        val ys = m.pathY
        if (xs.size < 2 || ys.size != xs.size) return

        val engaged = snap.frame.control.latActive || snap.frame.control.enabled
        val lead1 = snap.objects.firstOrNull { it.obj.role == "lead1" }?.obj
        val closingCaution = (lead1 != null && lead1.dRel in 2f..24f && lead1.vRel < -1.0f) || snap.frame.control.lead2PreDecel

        val baseHalfW = if (engaged) 0.85f else 0.55f
        for (i in 0 until xs.size - 1) {
            val d0 = xs[i]
            val d1 = xs[i + 1]
            if (d1 < 2.2f) continue
            val t0 = (d0 / 85f).coerceIn(0f, 1f)
            val t1 = (d1 / 85f).coerceIn(0f, 1f)

            val w0 = baseHalfW * (1f - 0.35f * t0)
            val w1 = baseHalfW * (1f - 0.35f * t1)
            val x0 = -ys[i]
            val x1 = -ys[i + 1]
            val z0 = -d0
            val z1 = -d1

            val (r0, g0, b0, a0) = ribbonColor(t0, engaged, closingCaution)
            val (r1, g1, b1, a1) = ribbonColor(t1, engaged, closingCaution)

            addGradQuad(
                x0 - w0, 0.04f, z0, r0, g0, b0, a0,
                x0 + w0, 0.04f, z0, r0, g0, b0, a0,
                x1 + w1, 0.04f, z1, r1, g1, b1, a1,
                x1 - w1, 0.04f, z1, r1, g1, b1, a1,
            )
        }

        // Animated glowing forward chevron arrows along ego path (matching mockup orange/blue arrows!)
        if (engaged) {
            val spacing = 14f
            val scroll = (snap.animTimeS * 14f) % spacing
            for (k in 0..3) {
                val dist = 6.5f + scroll + k * spacing
                if (dist > 54f) continue
                val yCar = sampleCurve(xs, ys, dist)
                val yAhead = sampleCurve(xs, ys, dist + 2f)
                val heading = atan2(-(yAhead - yCar), 2f)
                val fade = (1f - dist / 60f).coerceIn(0f, 1f)
                val cr = if (closingCaution) 1.0f else if (k >= 2) 1.0f else 0.20f
                val cg = if (closingCaution) 0.54f else if (k >= 2) 0.56f else 0.72f
                val cb = if (closingCaution) 0.18f else if (k >= 2) 0.18f else 1.0f
                drawGroundChevron(-yCar, -dist, heading, scale = 1.05f, cr, cg, cb, 0.85f * fade)
            }
        }
    }

    private fun ribbonColor(t: Float, engaged: Boolean, caution: Boolean): QuadColor {
        val alpha = ((1f - t) * 0.42f).coerceIn(0f, 0.45f)
        return when {
            !engaged -> QuadColor(0.45f, 0.52f, 0.62f, alpha * 0.55f)
            caution -> QuadColor(1.0f, 0.54f - 0.15f * t, 0.16f, alpha * 1.15f)
            else -> QuadColor(0.11f + 0.07f * t, 0.65f + 0.22f * t, 1.0f - 0.35f * t, alpha)
        }
    }

    private fun drawNavFloorArrow(snap: RenderSceneSnapshot) {
        val nav = snap.frame.navi
        if (!nav.active) return
        val dirSign = when (nav.turnType) {
            "left", "slight_left", "exit_left", "uturn" -> -1f   // -X in GL = left
            "right", "slight_right", "exit_right" -> 1f          // +X in GL = right
            else -> return
        }
        val maxShowDist = if (nav.turnType.startsWith("exit_")) 650f else 450f
        if (nav.distToTurnM > maxShowDist || nav.distToTurnM <= 0f) return

        val pulse = 0.72f + 0.28f * sin(snap.animTimeS * 4.5f)
        val xs = snap.frame.model.x
        val ys = snap.frame.model.pathY
        val baseDist = 14f
        val segs = 10
        val arrowLen = 22f
        val curvePtsX = FloatArray(segs + 1)
        val curvePtsZ = FloatArray(segs + 1)

        for (i in 0..segs) {
            val u = i / segs.toFloat()
            val d = baseDist + u * arrowLen
            val pathXGl = if (xs.size >= 2) -sampleCurve(xs, ys, d) else 0f
            val branchOffset = dirSign * (u * u) * 5.2f
            curvePtsX[i] = pathXGl + branchOffset
            curvePtsZ[i] = -d
        }

        // Draw seamless glowing cyan-blue curved shaft using continuous per-vertex normals
        val halfW = 0.42f
        val anx = FloatArray(segs + 1)
        val anz = FloatArray(segs + 1)
        for (i in 0..segs) {
            val iPrev = (i - 1).coerceAtLeast(0)
            val iNext = (i + 1).coerceAtMost(segs)
            val tx = curvePtsX[iNext] - curvePtsX[iPrev]
            val tz = curvePtsZ[iNext] - curvePtsZ[iPrev]
            val len = kotlin.math.hypot(tx, tz).coerceAtLeast(0.01f)
            anx[i] = -tz / len * halfW
            anz[i] = tx / len * halfW
        }
        for (i in 0 until segs) {
            val u0 = i / segs.toFloat()
            val u1 = (i + 1) / segs.toFloat()
            addGradQuad(
                curvePtsX[i] - anx[i], 0.08f, curvePtsZ[i] - anz[i], 0.14f, 0.62f, 1.0f, 0.25f + 0.65f * u0 * pulse,
                curvePtsX[i] + anx[i], 0.08f, curvePtsZ[i] + anz[i], 0.14f, 0.62f, 1.0f, 0.25f + 0.65f * u0 * pulse,
                curvePtsX[i + 1] + anx[i + 1], 0.08f, curvePtsZ[i + 1] + anz[i + 1], 0.20f, 0.85f, 1.0f, 0.25f + 0.65f * u1 * pulse,
                curvePtsX[i + 1] - anx[i + 1], 0.08f, curvePtsZ[i + 1] - anz[i + 1], 0.20f, 0.85f, 1.0f, 0.25f + 0.65f * u1 * pulse,
            )
        }

        // Arrowhead triangle at tip
        val tx = curvePtsX[segs]
        val tz = curvePtsZ[segs]
        val dx = tx - curvePtsX[segs - 1]
        val dz = tz - curvePtsZ[segs - 1]
        val len = kotlin.math.hypot(dx, dz).coerceAtLeast(0.01f)
        val fx = dx / len
        val fz = dz / len
        val rx = -fz
        val rz = fx
        addTri(
            tx + fx * 2.2f, 0.09f, tz + fz * 2.2f,
            tx - fx * 0.4f + rx * 1.45f, 0.09f, tz - fz * 0.4f + rz * 1.45f,
            tx - fx * 0.4f - rx * 1.45f, 0.09f, tz - fz * 0.4f - rz * 1.45f,
            0.22f, 0.88f, 1.0f, 0.95f * pulse,
        )
    }

    private fun drawEgoHeadlightBeams(snap: RenderSceneSnapshot) {
        val yawRad = (-snap.frame.ego.steerAngleDeg * 0.08f) * (PI.toFloat() / 180f)
        val c = cos(yawRad)
        val s = sin(yawRad)
        fun tx(x: Float, z: Float) = x * c - z * s
        fun tz(x: Float, z: Float) = x * s + z * c

        // Soft glowing cyan-green fan beam matching the mockup
        for (side in floatArrayOf(-0.68f, 0.68f)) {
            val sx = tx(side, -2.3f)
            val sz = tz(side, -2.3f)
            val farInnerX = tx(side * 0.6f, -15.0f)
            val farInnerZ = tz(side * 0.6f, -15.0f)
            val farOuterX = tx(side * 3.8f, -13.5f)
            val farOuterZ = tz(side * 3.8f, -13.5f)
            addGradTri(
                sx, 0.06f, sz, 0.22f, 0.92f, 0.78f, 0.34f,
                farInnerX, 0.06f, farInnerZ, 0.16f, 0.85f, 0.75f, 0.0f,
                farOuterX, 0.06f, farOuterZ, 0.16f, 0.85f, 0.75f, 0.0f,
            )
        }
    }

    private fun drawEgoVehicle(snap: RenderSceneSnapshot) {
        val yawDeg = (-snap.frame.ego.steerAngleDeg * 0.08f).coerceIn(-12f, 12f)
        // Sleek stylized blue-cyan sedan (4.8m long, 1.9m wide, 1.45m tall)
        drawStylizedCar(
            cx = 0f, cz = 0f,
            halfW = 0.94f, halfL = 2.35f, bodyH = 0.82f, roofH = 1.44f,
            yawRad = yawDeg * (PI.toFloat() / 180f),
            bodyR = 0.10f, bodyG = 0.56f, bodyB = 0.96f,
            roofR = 0.22f, roofG = 0.90f, roofB = 0.86f,
            alpha = 1.0f,
            isTruck = false,
            tailLights = true,
            blinkLeft = snap.frame.ego.leftBlinker && sin(snap.animTimeS * 10f) > 0f,
            blinkRight = snap.frame.ego.rightBlinker && sin(snap.animTimeS * 10f) > 0f,
        )
    }

    /**
     * Smooth C0-continuous longitudinal center Z for both front (`dRel >= 0`) and rear-side (`dRel < 0`)
     * objects, preventing overlap with ego's bumper while ensuring smooth overtaking transitions.
     */
    private fun vehicleCenterZ(dRel: Float, halfL: Float): Float {
        val frontRef = -(1.5f + 2.35f + halfL)
        val rearRef = 1.5f + halfL * 0.65f
        return when {
            dRel >= 1.5f -> -(dRel + 2.35f + halfL)
            dRel <= -1.5f -> -dRel + halfL * 0.65f
            else -> {
                val u = (dRel + 1.5f) / 3.0f
                rearRef + (frontRef - rearRef) * u
            }
        }
    }

    private fun vehicleHalfSize(kind: String): Pair<Float, Float> = when (kind) {
        "truck" -> 1.16f to 3.65f
        "motorcycle" -> 0.34f to 1.08f
        "bicycle" -> 0.24f to 0.88f
        "person" -> 0.30f to 0.24f
        "cone" -> 0.30f to 0.30f
        else -> 0.92f to 2.25f
    }

    private fun drawSurroundingVehicleBody(item: InterpolatedObject) {
        val o = item.obj
        if (o.dRel < -24.5f || o.dRel > 105f) return
        val (halfW, halfL) = vehicleHalfSize(o.kind)
        val cx = -o.yRel
        val cz = vehicleCenterZ(o.dRel, halfL)

        // Smooth fade at far rear distance (-17m..-24.5m)
        val rearFade = if (o.dRel < -17f) ((24.5f + o.dRel) / 7.5f).coerceIn(0f, 1f) else 1f
        val alpha = (0.94f * item.alpha * rearFade).coerceIn(0f, 1f)
        if (alpha <= 0.03f) return

        val isRearFlank = o.role == "left_rear" || o.role == "right_rear" || o.dRel <= 0.5f
        val (br, bg, bb) = when {
            o.role == "lead1" || o.role == "cut_in" -> Triple(0.45f, 0.51f, 0.62f)
            o.role == "lead2" -> Triple(0.40f, 0.45f, 0.55f)
            isRearFlank -> Triple(0.44f, 0.47f, 0.56f)
            else -> Triple(0.34f, 0.39f, 0.49f)
        }

        when (o.kind) {
            "truck" -> drawStylizedTruck(
                cx = cx, cz = cz,
                halfW = halfW, halfL = halfL,
                cabR = br * 0.88f, cabG = bg * 0.92f, cabB = (bb * 1.05f).coerceAtMost(1f),
                alpha = alpha,
                tailLights = o.dRel > -2.0f,
                headLights = isRearFlank,
            )
            "motorcycle" -> drawStylizedMotorcycle(
                cx = cx, cz = cz,
                alpha = alpha,
                tailLights = o.dRel > -2.0f,
                headLights = isRearFlank,
            )
            "bicycle" -> drawStylizedBicycle(cx = cx, cz = cz, alpha = alpha)
            "person" -> drawStylizedPerson(cx = cx, cz = cz, alpha = alpha)
            "cone" -> drawStylizedCone(cx = cx, cz = cz, alpha = alpha)
            else -> drawStylizedCar(
                cx = cx, cz = cz,
                halfW = halfW, halfL = halfL, bodyH = 0.78f, roofH = 1.42f,
                yawRad = 0f,
                bodyR = br, bodyG = bg, bodyB = bb,
                roofR = (br + 0.14f).coerceAtMost(1f),
                roofG = (bg + 0.14f).coerceAtMost(1f),
                roofB = (bb + 0.16f).coerceAtMost(1f),
                alpha = alpha,
                isTruck = false,
                tailLights = o.dRel > -2.0f,
                headLights = isRearFlank,
                blinkLeft = false,
                blinkRight = false,
            )
        }
    }

    /**
     * Subtle floor highlights (NO 3D wireframe cubes):
     * - Ego-lane `lead1` (orange) & `lead2` (sky-blue)
     * - Rear-side blindspot / flank vehicles (`left_rear` / `right_rear`): subtle amber/red warning pad
     * - Pedestrians & safety cones: warm amber caution pad
     */
    private fun drawLeadFloorAccent(item: InterpolatedObject, snap: RenderSceneSnapshot) {
        val o = item.obj
        if (o.dRel < -22f || o.dRel > 105f) return
        val (baseW, baseL) = vehicleHalfSize(o.kind)
        val cx = -o.yRel
        val cz = vehicleCenterZ(o.dRel, baseL)

        when {
            (o.role == "lead1" || o.role == "lead2") && o.dRel >= 1f -> {
                val halfW = baseW + 0.22f
                val halfL = baseL + 0.30f
                val (r, g, b) = if (o.role == "lead1") Triple(1.0f, 0.52f, 0.24f) else Triple(0.32f, 0.78f, 1.0f)
                val a = 0.30f * item.alpha
                addQuad(
                    cx - halfW, 0.045f, cz - halfL,
                    cx + halfW, 0.045f, cz - halfL,
                    cx + halfW, 0.045f, cz + halfL,
                    cx - halfW, 0.045f, cz + halfL,
                    r, g, b, a,
                )
            }
            o.role == "left_rear" || o.role == "right_rear" || (o.dRel in -13f..3.5f && kotlin.math.abs(o.yRel) in 1.65f..5.2f) -> {
                val isLeft = o.yRel > 0f
                val bsmHot = (isLeft && (snap.frame.ego.leftBlindspot || snap.frame.ego.leftBlinker)) ||
                    (!isLeft && (snap.frame.ego.rightBlindspot || snap.frame.ego.rightBlinker))
                val pulse = if (bsmHot) (0.76f + 0.24f * sin(snap.animTimeS * 8f)) else 1.0f
                val halfW = baseW + 0.28f
                val halfL = baseL + 0.34f
                val (r, g, b, baseA) = if (bsmHot) {
                    QuadColor(1.0f, 0.26f, 0.20f, 0.40f * pulse)
                } else {
                    QuadColor(1.0f, 0.60f, 0.16f, 0.24f)
                }
                addQuad(
                    cx - halfW, 0.045f, cz - halfL,
                    cx + halfW, 0.045f, cz - halfL,
                    cx + halfW, 0.045f, cz + halfL,
                    cx - halfW, 0.045f, cz + halfL,
                    r, g, b, baseA * item.alpha,
                )
            }
            o.kind == "person" || o.kind == "cone" -> {
                val pad = if (o.kind == "person") 0.58f else 0.48f
                addQuad(
                    cx - pad, 0.045f, cz - pad,
                    cx + pad, 0.045f, cz - pad,
                    cx + pad, 0.045f, cz + pad,
                    cx - pad, 0.045f, cz + pad,
                    1.0f, 0.58f, 0.12f, 0.30f * item.alpha,
                )
            }
        }
    }

    private fun drawStylizedTruck(
        cx: Float, cz: Float,
        halfW: Float, halfL: Float,
        cabR: Float, cabG: Float, cabB: Float,
        alpha: Float,
        tailLights: Boolean,
        headLights: Boolean,
    ) {
        // 1. Lower frame chassis spanning full length
        drawRotatedBox(
            cx, cz, 0.20f, 0.82f, halfW * 0.94f, halfL * 0.98f, 1f, 0f,
            0.22f, 0.25f, 0.30f, alpha,
        )
        // 2. Distinct Front Tractor Cab (front ~26% of truck, metallic steel-blue/slate)
        val cabHalfL = halfL * 0.26f
        val cabCenterZ = cz - halfL + cabHalfL
        drawRotatedBox(
            cx, cabCenterZ, 0.78f, 2.32f, halfW * 0.95f, cabHalfL, 1f, 0f,
            cabR, cabG, cabB, alpha,
        )
        // Dark tinted windshield band across tractor cab front
        addQuad(
            cx + halfW * 0.84f, 1.48f, cabCenterZ - cabHalfL - 0.02f,
            cx - halfW * 0.84f, 1.48f, cabCenterZ - cabHalfL - 0.02f,
            cx - halfW * 0.84f, 2.08f, cabCenterZ - cabHalfL - 0.02f,
            cx + halfW * 0.84f, 2.08f, cabCenterZ - cabHalfL - 0.02f,
            0.09f, 0.14f, 0.20f, alpha,
        )
        // 3. Tall Bright Silver-White Cargo Container Box (rear ~70% with visible cab gap!)
        val boxFrontZ = cz - halfL + cabHalfL * 2f + 0.22f
        val boxRearZ = cz + halfL
        val boxMidZ = (boxFrontZ + boxRearZ) * 0.5f
        val boxHalfL = ((boxRearZ - boxFrontZ) * 0.5f).coerceAtLeast(1.2f)
        drawRotatedBox(
            cx, boxMidZ, 0.82f, 2.88f, halfW, boxHalfL, 1f, 0f,
            0.78f, 0.82f, 0.88f, alpha,
        )
        // Rear cargo door center seam accent
        val zRear = cz + halfL + 0.02f
        if (tailLights) {
            // Twin lower red taillights
            addQuad(
                cx - halfW * 0.86f, 0.48f, zRear, cx - halfW * 0.44f, 0.48f, zRear,
                cx - halfW * 0.44f, 0.72f, zRear, cx - halfW * 0.86f, 0.72f, zRear,
                1.0f, 0.18f, 0.16f, alpha,
            )
            addQuad(
                cx + halfW * 0.44f, 0.48f, zRear, cx + halfW * 0.86f, 0.48f, zRear,
                cx + halfW * 0.86f, 0.72f, zRear, cx + halfW * 0.44f, 0.72f, zRear,
                1.0f, 0.18f, 0.16f, alpha,
            )
            // Top corner red clearance markers (iconic truck silhouette!)
            addQuad(
                cx - halfW * 0.92f, 2.66f, zRear, cx - halfW * 0.72f, 2.66f, zRear,
                cx - halfW * 0.72f, 2.82f, zRear, cx - halfW * 0.92f, 2.82f, zRear,
                1.0f, 0.22f, 0.18f, alpha,
            )
            addQuad(
                cx + halfW * 0.72f, 2.66f, zRear, cx + halfW * 0.92f, 2.66f, zRear,
                cx + halfW * 0.92f, 2.82f, zRear, cx + halfW * 0.72f, 2.82f, zRear,
                1.0f, 0.22f, 0.18f, alpha,
            )
        }
        if (headLights) {
            val zFront = cz - halfL - 0.03f
            addQuad(
                cx - halfW * 0.44f, 0.85f, zFront, cx - halfW * 0.86f, 0.85f, zFront,
                cx - halfW * 0.86f, 1.12f, zFront, cx - halfW * 0.44f, 1.12f, zFront,
                1.0f, 0.95f, 0.78f, alpha,
            )
            addQuad(
                cx + halfW * 0.86f, 0.85f, zFront, cx + halfW * 0.44f, 0.85f, zFront,
                cx + halfW * 0.44f, 1.12f, zFront, cx + halfW * 0.86f, 1.12f, zFront,
                1.0f, 0.95f, 0.78f, alpha,
            )
        }
    }

    private fun drawStylizedMotorcycle(
        cx: Float, cz: Float,
        alpha: Float,
        tailLights: Boolean,
        headLights: Boolean,
    ) {
        // Slim sporty dark motorcycle chassis
        drawRotatedBox(
            cx, cz, 0.16f, 0.74f, 0.26f, 1.04f, 1f, 0f,
            0.22f, 0.28f, 0.38f, alpha,
        )
        // Front aerodynamic fairing / windscreen
        drawRotatedBox(
            cx, cz - 0.52f, 0.72f, 1.08f, 0.24f, 0.34f, 1f, 0f,
            0.24f, 0.62f, 0.94f, alpha,
        )
        // Rider torso leaning slightly forward
        drawRotatedBox(
            cx, cz + 0.06f, 0.74f, 1.36f, 0.26f, 0.28f, 1f, 0f,
            0.34f, 0.40f, 0.50f, alpha,
        )
        // High-contrast rider helmet (immediately readable in bird's-eye!)
        drawRotatedBox(
            cx, cz + 0.02f, 1.36f, 1.66f, 0.18f, 0.18f, 1f, 0f,
            0.94f, 0.72f, 0.24f, alpha,
        )
        if (tailLights) {
            val zRear = cz + 1.06f
            addQuad(
                cx - 0.14f, 0.52f, zRear, cx + 0.14f, 0.52f, zRear,
                cx + 0.14f, 0.68f, zRear, cx - 0.14f, 0.68f, zRear,
                1.0f, 0.18f, 0.16f, alpha,
            )
        }
        if (headLights) {
            val zFront = cz - 1.06f
            addQuad(
                cx + 0.14f, 0.64f, zFront, cx - 0.14f, 0.64f, zFront,
                cx - 0.14f, 0.86f, zFront, cx + 0.14f, 0.86f, zFront,
                1.0f, 0.96f, 0.80f, alpha,
            )
        }
    }

    private fun drawStylizedBicycle(cx: Float, cz: Float, alpha: Float) {
        // Ultra-slim emerald-accented bicycle frame
        drawRotatedBox(
            cx, cz, 0.14f, 0.70f, 0.14f, 0.88f, 1f, 0f,
            0.18f, 0.76f, 0.56f, alpha,
        )
        // Handlebar crossbar
        drawRotatedBox(
            cx, cz - 0.42f, 0.78f, 0.90f, 0.30f, 0.06f, 1f, 0f,
            0.66f, 0.74f, 0.80f, alpha,
        )
        // Cyclist torso + helmet
        drawRotatedBox(
            cx, cz + 0.04f, 0.70f, 1.32f, 0.22f, 0.22f, 1f, 0f,
            0.30f, 0.58f, 0.72f, alpha,
        )
        drawRotatedBox(
            cx, cz + 0.02f, 1.32f, 1.56f, 0.15f, 0.15f, 1f, 0f,
            0.86f, 0.94f, 0.98f, alpha,
        )
    }

    private fun drawStylizedPerson(cx: Float, cz: Float, alpha: Float) {
        // Upright pedestrian legs + bright torso + head
        drawRotatedBox(
            cx, cz, 0.08f, 0.78f, 0.18f, 0.16f, 1f, 0f,
            0.26f, 0.30f, 0.40f, alpha,
        )
        drawRotatedBox(
            cx, cz, 0.78f, 1.36f, 0.28f, 0.20f, 1f, 0f,
            0.96f, 0.64f, 0.18f, alpha,
        )
        drawRotatedBox(
            cx, cz, 1.38f, 1.68f, 0.15f, 0.15f, 1f, 0f,
            0.94f, 0.86f, 0.78f, alpha,
        )
    }

    private fun drawStylizedCone(cx: Float, cz: Float, alpha: Float) {
        // Rubber base + safety orange cone tiers + white reflective band
        drawRotatedBox(cx, cz, 0.02f, 0.10f, 0.30f, 0.30f, 1f, 0f, 0.16f, 0.18f, 0.22f, alpha)
        drawRotatedBox(cx, cz, 0.10f, 0.40f, 0.23f, 0.23f, 1f, 0f, 1.0f, 0.40f, 0.08f, alpha)
        drawRotatedBox(cx, cz, 0.40f, 0.56f, 0.17f, 0.17f, 1f, 0f, 0.96f, 0.97f, 1.0f, alpha)
        drawRotatedBox(cx, cz, 0.56f, 0.86f, 0.11f, 0.11f, 1f, 0f, 1.0f, 0.42f, 0.08f, alpha)
    }

    private fun drawStylizedCar(
        cx: Float, cz: Float,
        halfW: Float, halfL: Float, bodyH: Float, roofH: Float,
        yawRad: Float,
        bodyR: Float, bodyG: Float, bodyB: Float,
        roofR: Float, roofG: Float, roofB: Float,
        alpha: Float,
        isTruck: Boolean,
        tailLights: Boolean,
        headLights: Boolean = false,
        blinkLeft: Boolean,
        blinkRight: Boolean,
    ) {
        val c = cos(yawRad)
        val s = sin(yawRad)
        fun wx(lx: Float, lz: Float) = cx + lx * c - lz * s
        fun wz(lx: Float, lz: Float) = cz + lx * s + lz * c

        // Lower chassis box
        drawRotatedBox(
            cx, cz, 0.14f, bodyH, halfW, halfL, c, s,
            bodyR, bodyG, bodyB, alpha,
        )
        // Upper cabin / truck cargo
        val cabHalfW = if (isTruck) halfW * 0.98f else halfW * 0.80f
        val cabFront = if (isTruck) -halfL * 0.92f else -halfL * 0.35f
        val cabRear = if (isTruck) halfL * 0.96f else halfL * 0.62f
        val cabMidZ = (cabFront + cabRear) * 0.5f
        val cabHalfL = (cabRear - cabFront) * 0.5f
        drawRotatedBox(
            wx(0f, cabMidZ), wz(0f, cabMidZ), bodyH, roofH, cabHalfW, cabHalfL, c, s,
            roofR, roofG, roofB, alpha,
        )

        // Rear tail light bar
        if (tailLights) {
            val zRear = halfL + 0.02f
            val y0 = 0.42f
            val y1 = 0.58f
            val lx0 = -halfW * 0.85f
            val lx1 = -halfW * 0.38f
            val rx0 = halfW * 0.38f
            val rx1 = halfW * 0.85f
            addQuad(
                wx(lx0, zRear), y0, wz(lx0, zRear), wx(lx1, zRear), y0, wz(lx1, zRear),
                wx(lx1, zRear), y1, wz(lx1, zRear), wx(lx0, zRear), y1, wz(lx0, zRear),
                1.0f, 0.20f, 0.18f, alpha,
            )
            addQuad(
                wx(rx0, zRear), y0, wz(rx0, zRear), wx(rx1, zRear), y0, wz(rx1, zRear),
                wx(rx1, zRear), y1, wz(rx1, zRear), wx(rx0, zRear), y1, wz(rx0, zRear),
                1.0f, 0.20f, 0.18f, alpha,
            )
        }

        // Front headlight accents (for rear-side vehicles facing forward toward ego)
        if (headLights) {
            val zFront = -halfL - 0.02f
            val y0 = 0.40f
            val y1 = 0.58f
            val lx0 = -halfW * 0.84f
            val lx1 = -halfW * 0.42f
            val rx0 = halfW * 0.42f
            val rx1 = halfW * 0.84f
            addQuad(
                wx(lx1, zFront), y0, wz(lx1, zFront), wx(lx0, zFront), y0, wz(lx0, zFront),
                wx(lx0, zFront), y1, wz(lx0, zFront), wx(lx1, zFront), y1, wz(lx1, zFront),
                1.0f, 0.96f, 0.80f, alpha,
            )
            addQuad(
                wx(rx1, zFront), y0, wz(rx1, zFront), wx(rx0, zFront), y0, wz(rx0, zFront),
                wx(rx0, zFront), y1, wz(rx0, zFront), wx(rx1, zFront), y1, wz(rx1, zFront),
                1.0f, 0.96f, 0.80f, alpha,
            )
        }

        // Amber turn signal corners on Ego car
        if (blinkLeft) {
            addQuad(
                wx(-halfW - 0.04f, -halfL * 0.8f), 0.35f, wz(-halfW - 0.04f, -halfL * 0.8f),
                wx(-halfW - 0.04f, halfL * 0.8f), 0.35f, wz(-halfW - 0.04f, halfL * 0.8f),
                wx(-halfW - 0.04f, halfL * 0.8f), 0.65f, wz(-halfW - 0.04f, halfL * 0.8f),
                wx(-halfW - 0.04f, -halfL * 0.8f), 0.65f, wz(-halfW - 0.04f, -halfL * 0.8f),
                1.0f, 0.76f, 0.12f, 0.95f,
            )
        }
        if (blinkRight) {
            addQuad(
                wx(halfW + 0.04f, halfL * 0.8f), 0.35f, wz(halfW + 0.04f, halfL * 0.8f),
                wx(halfW + 0.04f, -halfL * 0.8f), 0.35f, wz(halfW + 0.04f, -halfL * 0.8f),
                wx(halfW + 0.04f, -halfL * 0.8f), 0.65f, wz(halfW + 0.04f, -halfL * 0.8f),
                wx(halfW + 0.04f, halfL * 0.8f), 0.65f, wz(halfW + 0.04f, halfL * 0.8f),
                1.0f, 0.76f, 0.12f, 0.95f,
            )
        }
    }

    private fun drawRotatedBox(
        cx: Float, cz: Float, y0: Float, y1: Float, hw: Float, hl: Float,
        c: Float, s: Float, r: Float, g: Float, b: Float, a: Float,
    ) {
        fun wx(lx: Float, lz: Float) = cx + lx * c - lz * s
        fun wz(lx: Float, lz: Float) = cz + lx * s + lz * c
        val flx = wx(-hw, -hl); val flz = wz(-hw, -hl)
        val frx = wx(hw, -hl); val frz = wz(hw, -hl)
        val rrx = wx(hw, hl); val rrz = wz(hw, hl)
        val rlx = wx(-hw, hl); val rlz = wz(-hw, hl)

        // Top face (brightest)
        addQuad(flx, y1, flz, frx, y1, frz, rrx, y1, rrz, rlx, y1, rlz, r, g, b, a)
        // Rear face (facing camera, medium shaded)
        addQuad(rlx, y0, rlz, rrx, y0, rrz, rrx, y1, rrz, rlx, y1, rlz, r * 0.72f, g * 0.72f, b * 0.78f, a)
        // Left & right sides (darker for 3D depth)
        addQuad(flx, y0, flz, rlx, y0, rlz, rlx, y1, rlz, flx, y1, flz, r * 0.56f, g * 0.56f, b * 0.62f, a)
        addQuad(rrx, y0, rrz, frx, y0, frz, frx, y1, frz, rrx, y1, rrz, r * 0.62f, g * 0.62f, b * 0.68f, a)
        // Front face
        addQuad(frx, y0, frz, flx, y0, flz, flx, y1, flz, frx, y1, frz, r * 0.82f, g * 0.82f, b * 0.88f, a)
    }

    private fun drawGroundChevron(cx: Float, cz: Float, headingRad: Float, scale: Float, r: Float, g: Float, b: Float, a: Float) {
        val c = cos(headingRad)
        val s = sin(headingRad)
        fun wx(lx: Float, lz: Float) = cx + (lx * c - lz * s) * scale
        fun wz(lx: Float, lz: Float) = cz + (lx * s + lz * c) * scale
        val y = 0.07f
        // Bold forward arrow head + short stem
        addTri(wx(0f, -1.6f), y, wz(0f, -1.6f), wx(-1.1f, -0.2f), y, wz(-1.1f, -0.2f), wx(1.1f, -0.2f), y, wz(1.1f, -0.2f), r, g, b, a)
        addQuad(
            wx(-0.42f, -0.25f), y, wz(-0.42f, -0.25f),
            wx(0.42f, -0.25f), y, wz(0.42f, -0.25f),
            wx(0.42f, 1.35f), y, wz(0.42f, 1.35f),
            wx(-0.42f, 1.35f), y, wz(-0.42f, 1.35f),
            r, g, b, a * 0.9f,
        )
    }

    private fun drawPolylineRibbon(
        xs: List<Float>, ys: List<Float>, halfWidth: Float, yHeight: Float,
        r: Float, g: Float, b: Float, a: Float,
    ) {
        // Extend solid lines seamlessly behind ego car (-22m..0m) to bottom of screen
        if (xs.size >= 2) {
            val xRear = -sampleCurve(xs, ys, -22f)
            val x0 = -ys[0]
            addQuad(
                xRear - halfWidth, yHeight, 22f,
                xRear + halfWidth, yHeight, 22f,
                x0 + halfWidth, yHeight, -xs[0],
                x0 - halfWidth, yHeight, -xs[0],
                r, g, b, a,
            )
        }
        for (i in 0 until xs.size - 1) {
            val x0 = -ys[i]; val z0 = -xs[i]
            val x1 = -ys[i + 1]; val z1 = -xs[i + 1]
            addQuad(
                x0 - halfWidth, yHeight, z0,
                x0 + halfWidth, yHeight, z0,
                x1 + halfWidth, yHeight, z1,
                x1 - halfWidth, yHeight, z1,
                r, g, b, a,
            )
        }
    }

    private fun drawDashedPolyline(
        xs: List<Float>, ys: List<Float>, scrollM: Float, halfWidth: Float, yHeight: Float,
        r: Float, g: Float, b: Float, a: Float,
    ) {
        val dashLen = 3.8f
        val period = 9.0f
        val startOffset = scrollM % period
        var d = -26f - startOffset
        val maxD = xs.lastOrNull() ?: 100f
        while (d < maxD) {
            val d0 = d.coerceAtLeast(-22f)
            val d1 = min(d + dashLen, maxD)
            if (d1 > d0 + 0.3f) {
                val x0 = -sampleCurve(xs, ys, d0)
                val x1 = -sampleCurve(xs, ys, d1)
                addQuad(
                    x0 - halfWidth, yHeight, -d0,
                    x0 + halfWidth, yHeight, -d0,
                    x1 + halfWidth, yHeight, -d1,
                    x1 - halfWidth, yHeight, -d1,
                    r, g, b, a,
                )
            }
            d += period
        }
    }

    private fun sampleCurve(xs: List<Float>, ys: List<Float>, d: Float): Float {
        if (xs.isEmpty()) return 0f
        if (d <= xs.first()) {
            if (xs.size >= 2) {
                val slope = (ys[1] - ys[0]) / (xs[1] - xs[0]).coerceAtLeast(0.5f)
                return ys[0] + slope * (d - xs[0])
            }
            return ys.first()
        }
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

    private fun projectLabels(items: List<InterpolatedObject>, snap: RenderSceneSnapshot) {
        val out = ArrayList<ProjectedObjectLabel>(2)
        val m = snap.frame.model
        // Strictly ego's current lane ONLY: lead1 (앞차) and lead2 (앞의 앞차, when detected)
        val candidates = items
            .filter { item ->
                val o = item.obj
                if (o.role != "lead1" && o.role != "lead2") return@filter false
                if (o.dRel !in 1f..104f || item.alpha <= 0.25f) return@filter false
                val laneCenterY = if (m.x.size >= 2 && m.pathY.size == m.x.size) sampleCurve(m.x, m.pathY, o.dRel) else 0f
                kotlin.math.abs(o.yRel - laneCenterY) <= 2.2f
            }
            .sortedBy { if (it.obj.role == "lead1") 0 else 1 }
            .take(2)

        for (item in candidates) {
            val o = item.obj
            val (_, halfL) = vehicleHalfSize(o.kind)
            val anchorY = when (o.kind) {
                "truck" -> 2.95f
                "motorcycle", "bicycle", "person" -> 1.75f
                else -> 1.55f
            }
            val sideOffset = if (o.role == "lead2") -1.6f else 1.5f
            tmpVec4[0] = -o.yRel + sideOffset
            tmpVec4[1] = anchorY
            tmpVec4[2] = vehicleCenterZ(o.dRel, halfL)
            tmpVec4[3] = 1f
            Matrix.multiplyMV(tmpOut4, 0, mvpMatrix, 0, tmpVec4, 0)
            val w = tmpOut4[3]
            if (w <= 0.1f) continue
            val ndcX = tmpOut4[0] / w
            val ndcY = tmpOut4[1] / w
            val nx = (ndcX + 1f) * 0.5f
            val ny = (1f - ndcY) * 0.5f
            if (nx !in 0.08f..0.90f || ny !in 0.08f..0.88f) continue

            val warn = (o.role == "lead1" && o.dRel < 18f) || (o.role == "lead2" && snap.frame.control.lead2PreDecel)

            out.add(
                ProjectedObjectLabel(
                    id = o.id,
                    role = o.role,
                    kind = o.kind,
                    dRel = o.dRel,
                    vAbsKph = o.vAbsKph,
                    vRel = o.vRel,
                    normX = nx,
                    normY = ny,
                    isWarning = warn,
                    isPrimary = o.role == "lead1",
                    alpha = item.alpha,
                )
            )
        }
        onLabelsProjected(out)
    }

    private fun addTri(
        x0: Float, y0: Float, z0: Float,
        x1: Float, y1: Float, z1: Float,
        x2: Float, y2: Float, z2: Float,
        r: Float, g: Float, b: Float, a: Float,
    ) {
        addGradTri(x0, y0, z0, r, g, b, a, x1, y1, z1, r, g, b, a, x2, y2, z2, r, g, b, a)
    }

    private fun addGradTri(
        x0: Float, y0: Float, z0: Float, r0: Float, g0: Float, b0: Float, a0: Float,
        x1: Float, y1: Float, z1: Float, r1: Float, g1: Float, b1: Float, a1: Float,
        x2: Float, y2: Float, z2: Float, r2: Float, g2: Float, b2: Float, a2: Float,
    ) {
        if (triVertCount + 3 > MAX_VERTS) return
        putTriVert(x0, y0, z0, r0, g0, b0, a0)
        putTriVert(x1, y1, z1, r1, g1, b1, a1)
        putTriVert(x2, y2, z2, r2, g2, b2, a2)
    }

    private fun addQuad(
        x0: Float, y0: Float, z0: Float,
        x1: Float, y1: Float, z1: Float,
        x2: Float, y2: Float, z2: Float,
        x3: Float, y3: Float, z3: Float,
        r: Float, g: Float, b: Float, a: Float,
    ) {
        addGradQuad(
            x0, y0, z0, r, g, b, a,
            x1, y1, z1, r, g, b, a,
            x2, y2, z2, r, g, b, a,
            x3, y3, z3, r, g, b, a,
        )
    }

    private fun addGradQuad(
        x0: Float, y0: Float, z0: Float, r0: Float, g0: Float, b0: Float, a0: Float,
        x1: Float, y1: Float, z1: Float, r1: Float, g1: Float, b1: Float, a1: Float,
        x2: Float, y2: Float, z2: Float, r2: Float, g2: Float, b2: Float, a2: Float,
        x3: Float, y3: Float, z3: Float, r3: Float, g3: Float, b3: Float, a3: Float,
    ) {
        if (triVertCount + 6 > MAX_VERTS) return
        putTriVert(x0, y0, z0, r0, g0, b0, a0)
        putTriVert(x1, y1, z1, r1, g1, b1, a1)
        putTriVert(x2, y2, z2, r2, g2, b2, a2)
        putTriVert(x0, y0, z0, r0, g0, b0, a0)
        putTriVert(x2, y2, z2, r2, g2, b2, a2)
        putTriVert(x3, y3, z3, r3, g3, b3, a3)
    }

    private fun putTriVert(x: Float, y: Float, z: Float, r: Float, g: Float, b: Float, a: Float) {
        val o = triVertCount * FLOATS_PER_VERT
        triFloats[o] = x; triFloats[o + 1] = y; triFloats[o + 2] = z
        triFloats[o + 3] = r; triFloats[o + 4] = g; triFloats[o + 5] = b; triFloats[o + 6] = a
        triVertCount++
    }

    private fun addLine(
        x0: Float, y0: Float, z0: Float,
        x1: Float, y1: Float, z1: Float,
        r: Float, g: Float, b: Float, a: Float,
    ) {
        if (lineVertCount + 2 > MAX_LINE_VERTS) return
        var o = lineVertCount * FLOATS_PER_VERT
        lineFloats[o] = x0; lineFloats[o + 1] = y0; lineFloats[o + 2] = z0
        lineFloats[o + 3] = r; lineFloats[o + 4] = g; lineFloats[o + 5] = b; lineFloats[o + 6] = a
        lineVertCount++
        o = lineVertCount * FLOATS_PER_VERT
        lineFloats[o] = x1; lineFloats[o + 1] = y1; lineFloats[o + 2] = z1
        lineFloats[o + 3] = r; lineFloats[o + 4] = g; lineFloats[o + 5] = b; lineFloats[o + 6] = a
        lineVertCount++
    }

    private fun flushBatches(depthWrite: Boolean) {
        GLES30.glDepthMask(depthWrite)
        val strideBytes = FLOATS_PER_VERT * 4

        if (triVertCount > 0) {
            triBuffer.clear()
            triBuffer.put(triFloats, 0, triVertCount * FLOATS_PER_VERT)
            triBuffer.position(0)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, strideBytes, triBuffer)
            triBuffer.position(3)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 4, GLES30.GL_FLOAT, false, strideBytes, triBuffer)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, triVertCount)
        }

        if (lineVertCount > 0) {
            GLES30.glLineWidth(2.4f)
            lineBuffer.clear()
            lineBuffer.put(lineFloats, 0, lineVertCount * FLOATS_PER_VERT)
            lineBuffer.position(0)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, strideBytes, lineBuffer)
            lineBuffer.position(3)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 4, GLES30.GL_FLOAT, false, strideBytes, lineBuffer)
            GLES30.glDrawArrays(GLES30.GL_LINES, 0, lineVertCount)
        }
        GLES30.glDepthMask(true)
    }

    private data class QuadColor(val r: Float, val g: Float, val b: Float, val a: Float)

    companion object {
        private const val FLOATS_PER_VERT = 7
        private const val MAX_VERTS = 16384
        private const val MAX_LINE_VERTS = 4096
    }
}
