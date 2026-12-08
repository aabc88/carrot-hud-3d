package com.carrothud.app.data.interp

import com.carrothud.app.data.model.HudTelemetryFrame
import com.carrothud.app.data.model.LaneLineData
import com.carrothud.app.data.model.ModelGeometry
import com.carrothud.app.data.model.RoadEdgeData
import com.carrothud.app.data.model.TrackedObject

data class InterpolatedObject(
    val obj: TrackedObject,
    val alpha: Float, // 0..1 smooth fade-in / fade-out
)

data class RenderSceneSnapshot(
    val frame: HudTelemetryFrame,
    val objects: List<InterpolatedObject>,
    val roadScrollM: Float,
    val animTimeS: Float,
)

/**
 * Lock-light 20Hz -> 60fps telemetry interpolator.
 * Linearly blends ego kinematics, road splines, and track-ID-matched vehicles
 * between consecutive 20Hz frames so OpenGL ES renders butter-smooth 60fps motion.
 */
class TelemetryInterpolator {
    private val lock = Any()
    private var prevFrame: HudTelemetryFrame? = null
    private var currFrame: HudTelemetryFrame = HudTelemetryFrame()
    private var currArrivalNs: Long = 0L
    private var intervalSec: Float = 0.05f

    private var lastSampleNs: Long = 0L
    private var roadScrollM: Float = 0f
    private val startNs: Long = System.nanoTime()

    private class TrackAlphaState(
        var prev: TrackedObject,
        var curr: TrackedObject,
        var firstSeenNs: Long,
        var lastSeenNs: Long,
        var alive: Boolean,
    )

    private val trackStates = LinkedHashMap<Int, TrackAlphaState>()

    fun pushFrame(frame: HudTelemetryFrame) {
        val nowNs = System.nanoTime()
        synchronized(lock) {
            if (currArrivalNs > 0L) {
                val dt = ((nowNs - currArrivalNs) / 1e9f).coerceIn(0.025f, 0.15f)
                intervalSec = intervalSec * 0.7f + dt * 0.3f
            }
            prevFrame = currFrame
            currFrame = frame
            currArrivalNs = nowNs

            val seenIds = HashSet<Int>(frame.objects.size * 2)
            for (obj in frame.objects) {
                seenIds.add(obj.id)
                val existing = trackStates[obj.id]
                if (existing != null) {
                    val jumped = kotlin.math.abs(existing.curr.dRel - obj.dRel) > 8.5f ||
                        kotlin.math.abs(existing.curr.yRel - obj.yRel) > 3.5f
                    existing.prev = if (jumped) obj else existing.curr
                    existing.curr = obj
                    if (jumped) existing.firstSeenNs = nowNs
                    existing.lastSeenNs = nowNs
                    existing.alive = true
                } else {
                    trackStates[obj.id] = TrackAlphaState(
                        prev = obj,
                        curr = obj,
                        firstSeenNs = nowNs,
                        lastSeenNs = nowNs,
                        alive = true,
                    )
                }
            }
            val it = trackStates.entries.iterator()
            while (it.hasNext()) {
                val st = it.next().value
                if (st.curr.id !in seenIds) {
                    st.alive = false
                    if ((nowNs - st.lastSeenNs) > 260_000_000L) {
                        it.remove()
                    }
                }
            }
        }
    }

    fun sample(nowNs: Long = System.nanoTime()): RenderSceneSnapshot {
        synchronized(lock) {
            val dtRender = if (lastSampleNs > 0L) {
                ((nowNs - lastSampleNs) / 1e9f).coerceIn(0f, 0.1f)
            } else {
                0.016f
            }
            lastSampleNs = nowNs

            val curr = currFrame
            val prev = prevFrame
            val t = if (prev != null && currArrivalNs > 0L) {
                ((nowNs - currArrivalNs) / (intervalSec * 1e9f)).coerceIn(0f, 1.1f)
            } else {
                1f
            }

            val vEgoMs = if (prev != null) lerp(prev.ego.vEgoMs, curr.ego.vEgoMs, t) else curr.ego.vEgoMs
            val vEgoKph = if (prev != null) lerp(prev.ego.vEgoKph, curr.ego.vEgoKph, t) else curr.ego.vEgoKph
            val steerDeg = if (prev != null) lerp(prev.ego.steerAngleDeg, curr.ego.steerAngleDeg, t) else curr.ego.steerAngleDeg

            roadScrollM = (roadScrollM + vEgoMs.coerceAtLeast(0f) * dtRender) % 10000f

            val blendedModel = if (prev != null && prev.model.x.size == curr.model.x.size && curr.model.x.isNotEmpty()) {
                blendModel(prev.model, curr.model, t)
            } else {
                curr.model
            }

            val blendedFrame = curr.copy(
                ego = curr.ego.copy(vEgoMs = vEgoMs, vEgoKph = vEgoKph, steerAngleDeg = steerDeg),
                model = blendedModel,
            )

            val outObjects = ArrayList<InterpolatedObject>(trackStates.size)
            for (st in trackStates.values) {
                val fadeIn = ((nowNs - st.firstSeenNs) / 150_000_000f).coerceIn(0f, 1f)
                val fadeOut = if (st.alive) 1f else (1f - (nowNs - st.lastSeenNs) / 250_000_000f).coerceIn(0f, 1f)
                val a = (fadeIn * fadeOut).coerceIn(0f, 1f)
                if (a <= 0.02f) continue
                val blendedObj = st.curr.copy(
                    dRel = lerp(st.prev.dRel, st.curr.dRel, t),
                    yRel = lerp(st.prev.yRel, st.curr.yRel, t),
                    vRel = lerp(st.prev.vRel, st.curr.vRel, t),
                )
                outObjects.add(InterpolatedObject(blendedObj, a))
            }

            return RenderSceneSnapshot(
                frame = blendedFrame,
                objects = outObjects,
                roadScrollM = roadScrollM,
                animTimeS = (nowNs - startNs) / 1e9f,
            )
        }
    }

    private fun blendModel(a: ModelGeometry, b: ModelGeometry, t: Float): ModelGeometry {
        val pathY = lerpList(a.pathY, b.pathY, t)
        val lanes = b.lanes.mapIndexed { idx, laneB ->
            val laneA = a.lanes.getOrNull(idx)
            if (laneA != null && laneA.y.size == laneB.y.size) {
                LaneLineData(
                    y = lerpList(laneA.y, laneB.y, t),
                    prob = lerp(laneA.prob, laneB.prob, t),
                    style = laneB.style,
                )
            } else {
                laneB
            }
        }
        val edges = b.roadEdges.mapIndexed { idx, edgeB ->
            val edgeA = a.roadEdges.getOrNull(idx)
            if (edgeA != null && edgeA.y.size == edgeB.y.size) {
                RoadEdgeData(
                    y = lerpList(edgeA.y, edgeB.y, t),
                    std = lerp(edgeA.std, edgeB.std, t),
                )
            } else {
                edgeB
            }
        }
        return ModelGeometry(x = b.x, pathY = pathY, lanes = lanes, roadEdges = edges)
    }

    private fun lerpList(a: List<Float>, b: List<Float>, t: Float): List<Float> {
        if (a.size != b.size) return b
        return List(b.size) { i -> lerp(a[i], b[i], t) }
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
