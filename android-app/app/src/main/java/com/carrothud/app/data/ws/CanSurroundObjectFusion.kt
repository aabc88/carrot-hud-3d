package com.carrothud.app.data.ws

import com.carrothud.app.data.model.HudTelemetryFrame
import com.carrothud.app.data.model.TrackedObject
import kotlin.math.abs
import kotlin.math.max

/**
 * Fuses K8 PE CAN `carState.stockDisplayIcons` (`CCNC_0x162` 6-zone icons), corner radar tracks,
 * and OEM BSM (`leftBlindspot` / `rightBlindspot`) into the 3D scene's surrounding vehicle list,
 * while strictly locking each vehicle's resolved 3D shape (`car`, `truck`, `motorcycle`, `bicycle`,
 * `person`, `cone`) until that vehicle completely disappears.
 *
 * Shape-lock guarantees:
 * 1. Once a track's concrete shape is confirmed by CAN (or settled after the brief initial
 *    classification window for radar-only tracks), its `kind` NEVER flickers or changes while visible.
 * 2. The lock is held through brief occlusions up to [DISAPPEAR_GRACE_MS] (2.0s) and seamlessly
 *    handed off spatially across radar <-> CAN ID transitions.
 * 3. Only after a vehicle disappears for >= [DISAPPEAR_GRACE_MS] (or a synthetic CAN zone slot
 *    jumps > [SLOT_NEW_VEHICLE_JUMP_M] to an unrelated distant target) can a new vehicle acquire
 *    a fresh shape.
 */
class CanSurroundObjectFusion {

    private data class LockedShapeEntry(
        var lockedKind: String,
        var canLocked: Boolean,
        val firstSeenMs: Long,
        var lastSeenMs: Long,
        var lastDRel: Float,
        var lastYRel: Float,
    )

    private val lock = Any()
    private val shapeRegistry = HashMap<Int, LockedShapeEntry>()

    fun reset() {
        synchronized(lock) {
            shapeRegistry.clear()
        }
    }

    fun fuse(
        frame: HudTelemetryFrame,
        rawCan: RawCanCarStateSnapshot = RawCanCarStateSnapshot(),
        nowMs: Long = System.currentTimeMillis(),
    ): HudTelemetryFrame {
        val objects = ArrayList<TrackedObject>(frame.objects.size + 6)
        objects.addAll(frame.objects)

        val iconsFresh = rawCan.updatedAtMs > 0L &&
            (nowMs - rawCan.updatedAtMs) in 0L..CAN_ICON_FRESH_MS &&
            rawCan.stockDisplayIconMonoTime > 0L &&
            rawCan.stockDisplayIconAgeMs <= MAX_ICON_AGE_MS

        val activeIcons = if (iconsFresh) {
            rawCan.stockDisplayIcons.filter { it.zone in 0..5 && !it.isSaturated }
        } else {
            emptyList()
        }

        val leftIsYellow = (frame.ego.leftLaneLine / 10) == 2
        val rightIsHardBarrier = frame.ego.rightLaneLine > 0 &&
            ((frame.ego.rightLaneLine / 10) == 2 || (frame.ego.rightLaneLine % 10) in listOf(3, 8))

        // 1. Match fresh CAN stockDisplayIcons onto existing radar/vision tracks to capture object shapes
        val canMatchedKinds = HashMap<Int, String>()
        val usedTrackIndices = HashSet<Int>()
        val matchedIconZones = HashSet<Int>()

        // Process concrete-shape icons first so they get first pick of matching radar tracks
        val orderedIcons = activeIcons.sortedBy { if (it.kind == "unknown") 1 else 0 }
        for (icon in orderedIcons) {
            val bestIdx = findBestMatchingTrack(icon, objects, usedTrackIndices)
            if (bestIdx >= 0) {
                usedTrackIndices.add(bestIdx)
                matchedIconZones.add(icon.zone)
                val matchedObj = objects[bestIdx]
                if (icon.kind != "unknown") {
                    canMatchedKinds[matchedObj.id] = icon.kind
                }
                // Upgrade rear-side role if matched by LR (zone 4) or RR (zone 5)
                if (icon.zone == 4 && matchedObj.role == "surround") {
                    objects[bestIdx] = matchedObj.copy(role = "left_rear")
                } else if (icon.zone == 5 && matchedObj.role == "surround") {
                    objects[bestIdx] = matchedObj.copy(role = "right_rear")
                }
            }
        }

        // 2. Synthesize unmatched CAN stockDisplayIcons (critical for rear-side LR/RR & non-radar cones/motos/pedestrians)
        for (icon in activeIcons) {
            if (icon.zone in matchedIconZones) continue
            if (icon.dRel !in -24.5f..95f) continue
            if (leftIsYellow && icon.yRel > 1.75f) continue // Honor same-direction-only rule across yellow divider

            // Keep close flank objects clearly outside ego car width so they never clip ego body
            val safeY = adjustFlankLateralClearance(icon.zone, icon.dRel, icon.yRel)

            // Skip if an existing object already occupies the exact same spot
            val dup = objects.any { abs(it.dRel - icon.dRel) < 3.2f && abs(it.yRel - safeY) < 1.35f }
            if (dup) continue

            val synthId = SYNTH_CAN_ICON_BASE_ID + icon.zone
            val role = resolveSyntheticIconRole(icon.zone, icon.dRel, objects)
            val resolvedKind = if (icon.kind == "unknown") "car" else icon.kind
            val synthSpeedKph = when (resolvedKind) {
                "cone", "person" -> 0f
                else -> frame.ego.vEgoKph.coerceAtLeast(15f)
            }
            objects.add(
                TrackedObject(
                    id = synthId,
                    role = role,
                    kind = resolvedKind,
                    source = SOURCE_CAN_STOCK_ICON,
                    dRel = icon.dRel,
                    yRel = safeY,
                    vRel = 0f,
                    vAbsKph = synthSpeedKph,
                    prob = 0.88f,
                )
            )
            if (icon.kind != "unknown") {
                canMatchedKinds[synthId] = icon.kind
            }
        }

        // 3. Fallback OEM BSM rear-side vehicle silhouette when leftBlindspot / rightBlindspot fires
        //    and neither corner radar nor CCNC_0x162 already placed a car on that rear flank.
        if (frame.ego.leftBlindspot && !leftIsYellow) {
            val hasLeftFlank = objects.any { it.yRel in 1.4f..5.6f && it.dRel in -15f..4.5f }
            if (!hasLeftFlank) {
                objects.add(
                    TrackedObject(
                        id = SYNTH_BSM_LEFT_ID,
                        role = "left_rear",
                        kind = "car",
                        source = SOURCE_CAN_BSM,
                        dRel = -3.8f,
                        yRel = 3.25f,
                        vRel = 0f,
                        vAbsKph = frame.ego.vEgoKph.coerceAtLeast(20f),
                        prob = 0.85f,
                    )
                )
            }
        }
        if (frame.ego.rightBlindspot && !rightIsHardBarrier) {
            val hasRightFlank = objects.any { it.yRel in -5.6f..-1.4f && it.dRel in -15f..4.5f }
            if (!hasRightFlank) {
                objects.add(
                    TrackedObject(
                        id = SYNTH_BSM_RIGHT_ID,
                        role = "right_rear",
                        kind = "car",
                        source = SOURCE_CAN_BSM,
                        dRel = -3.8f,
                        yRel = -3.25f,
                        vRel = 0f,
                        vAbsKph = frame.ego.vEgoKph.coerceAtLeast(20f),
                        prob = 0.85f,
                    )
                )
            }
        }

        // 4. Apply strict per-track sticky shape lock until disappearance
        val lockedObjects = applyStickyShapeLocks(objects, canMatchedKinds, nowMs)
        return frame.copy(objects = lockedObjects)
    }

    private fun findBestMatchingTrack(
        icon: DecodedStockDisplayIcon,
        objects: List<TrackedObject>,
        usedIndices: Set<Int>,
    ): Int {
        var bestIdx = -1
        var bestScore = Float.MAX_VALUE
        val distTol = when (icon.zone) {
            0 -> max(7.0f, icon.dRel * 0.22f)
            1 -> max(6.5f, icon.dRel * 0.20f)
            2, 3 -> max(6.0f, icon.dRel * 0.20f)
            4, 5 -> 6.8f
            else -> 5.0f
        }
        val latTol = when (icon.zone) {
            0, 1 -> 1.95f
            2, 3 -> 2.3f
            4, 5 -> 2.5f
            else -> 1.8f
        }

        for (i in objects.indices) {
            if (i in usedIndices) continue
            val o = objects[i]
            val zoneOk = when (icon.zone) {
                0, 1 -> o.dRel >= 0.5f && abs(o.yRel) <= 2.3f
                2 -> o.dRel >= -2.5f && o.yRel >= 1.0f
                3 -> o.dRel >= -2.5f && o.yRel <= -1.0f
                4 -> o.dRel <= 3.5f && o.yRel >= 1.0f
                5 -> o.dRel <= 3.5f && o.yRel <= -1.0f
                else -> false
            }
            if (!zoneOk) continue

            val dd = abs(o.dRel - icon.dRel)
            val dy = abs(o.yRel - icon.yRel)
            if (dd > distTol || dy > latTol) continue

            // Small preference bonus for primary roles matching their canonical CAN zone
            val roleBonus = when {
                icon.zone == 0 && o.role == "lead1" -> -1.5f
                icon.zone == 1 && o.role == "lead2" -> -1.2f
                icon.zone == 2 && o.role == "left_lead" -> -0.8f
                icon.zone == 3 && o.role == "right_lead" -> -0.8f
                icon.zone == 4 && o.role == "left_rear" -> -0.8f
                icon.zone == 5 && o.role == "right_rear" -> -0.8f
                else -> 0f
            }
            val score = dd + dy * 2.4f + roleBonus
            if (score < bestScore) {
                bestScore = score
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun adjustFlankLateralClearance(zone: Int, dRel: Float, yRel: Float): Float {
        if (zone !in 2..5) return yRel
        if (dRel !in -5.0f..5.0f) return yRel
        return when (zone) {
            2, 4 -> yRel.coerceAtLeast(2.35f)
            3, 5 -> yRel.coerceAtMost(-2.35f)
            else -> yRel
        }
    }

    private fun resolveSyntheticIconRole(zone: Int, dRel: Float, existing: List<TrackedObject>): String = when (zone) {
        0 -> if (existing.none { it.role == "lead1" }) "lead1" else "surround"
        1 -> {
            val lead1D = existing.firstOrNull { it.role == "lead1" }?.dRel ?: 4f
            if (existing.none { it.role == "lead2" } && dRel >= lead1D + 4f) "lead2" else "surround"
        }
        2 -> "left_lead"
        3 -> "right_lead"
        4 -> "left_rear"
        5 -> "right_rear"
        else -> "surround"
    }

    private fun applyStickyShapeLocks(
        objects: List<TrackedObject>,
        canMatchedKinds: Map<Int, String>,
        nowMs: Long,
    ): List<TrackedObject> = synchronized(lock) {
        // Evict tracks that have been completely gone for >= DISAPPEAR_GRACE_MS
        val evictIt = shapeRegistry.entries.iterator()
        while (evictIt.hasNext()) {
            val entry = evictIt.next().value
            if (nowMs - entry.lastSeenMs >= DISAPPEAR_GRACE_MS || nowMs < entry.lastSeenMs - 5_000L) {
                evictIt.remove()
            }
        }

        val currentIds = HashSet<Int>(objects.size * 2)
        for (o in objects) currentIds.add(o.id)

        val out = ArrayList<TrackedObject>(objects.size)
        for (o in objects) {
            val canKind = canMatchedKinds[o.id]?.takeIf { it in VALID_CONCRETE_KINDS }
            val fallbackKind = o.kind.takeIf { it in VALID_CONCRETE_KINDS } ?: "car"
            var existing = shapeRegistry[o.id]

            // Synthetic zone slots (500..505) reuse one ID per zone: if a brand-new distant vehicle
            // replaces a departed vehicle (>9m instantaneous jump), reset that slot's lock cleanly.
            if (existing != null && o.id in SYNTH_CAN_ICON_BASE_ID..(SYNTH_CAN_ICON_BASE_ID + 5)) {
                val jumped = abs(o.dRel - existing.lastDRel) > SLOT_NEW_VEHICLE_JUMP_M
                if (jumped) {
                    shapeRegistry.remove(o.id)
                    existing = null
                }
            }

            if (existing == null) {
                // Check for spatial handoff from a recently-disappeared track (e.g., CAN 504 <-> radar ID 17)
                val handoffId = findSpatialHandoffCandidate(o, currentIds, nowMs)
                if (handoffId != null) {
                    val inherited = shapeRegistry.remove(handoffId)!!
                    inherited.lastSeenMs = nowMs
                    inherited.lastDRel = o.dRel
                    inherited.lastYRel = o.yRel
                    // If the previous track was still awaiting initial CAN classification, lock CAN kind now
                    if (!inherited.canLocked && canKind != null) {
                        inherited.lockedKind = canKind
                        inherited.canLocked = true
                    }
                    shapeRegistry[o.id] = inherited
                    out.add(o.copy(kind = inherited.lockedKind))
                    continue
                }

                // Brand-new track: lock immediately if CAN-confirmed or explicit non-default shape!
                val initialKind = canKind ?: fallbackKind
                val initiallyLocked = (canKind != null) || (o.source == SOURCE_CAN_STOCK_ICON) || (fallbackKind != "car")
                shapeRegistry[o.id] = LockedShapeEntry(
                    lockedKind = initialKind,
                    canLocked = initiallyLocked,
                    firstSeenMs = nowMs,
                    lastSeenMs = nowMs,
                    lastDRel = o.dRel,
                    lastYRel = o.yRel,
                )
                out.add(o.copy(kind = initialKind))
            } else {
                existing.lastSeenMs = nowMs
                existing.lastDRel = o.dRel
                existing.lastYRel = o.yRel

                if (!existing.canLocked) {
                    if (canKind != null) {
                        // First concrete CAN classification for this radar track -> LOCK until disappearance!
                        existing.lockedKind = canKind
                        existing.canLocked = true
                    } else if (nowMs - existing.firstSeenMs >= INITIAL_CAN_RESOLVE_MS) {
                        // Track already displayed for >1.5s without CAN override -> lock current shape so it never morphs later!
                        existing.canLocked = true
                    }
                }
                // Once `canLocked == true`, `existing.lockedKind` NEVER changes until the track disappears!
                out.add(o.copy(kind = existing.lockedKind))
            }
        }
        out
    }

    private fun findSpatialHandoffCandidate(
        obj: TrackedObject,
        currentIds: Set<Int>,
        nowMs: Long,
    ): Int? {
        var bestId: Int? = null
        var bestScore = Float.MAX_VALUE
        for ((id, entry) in shapeRegistry) {
            if (id in currentIds) continue
            if (nowMs - entry.lastSeenMs > SPATIAL_HANDOFF_MS) continue
            val dd = abs(obj.dRel - entry.lastDRel)
            val dy = abs(obj.yRel - entry.lastYRel)
            if (dd <= 3.8f && dy <= 1.45f) {
                val score = dd + dy * 2.5f
                if (score < bestScore) {
                    bestScore = score
                    bestId = id
                }
            }
        }
        return bestId
    }

    companion object {
        const val CAN_ICON_FRESH_MS = 800L
        const val MAX_ICON_AGE_MS = 500
        const val DISAPPEAR_GRACE_MS = 2_000L
        const val INITIAL_CAN_RESOLVE_MS = 1_500L
        const val SPATIAL_HANDOFF_MS = 1_200L
        const val SLOT_NEW_VEHICLE_JUMP_M = 9.0f

        const val SYNTH_CAN_ICON_BASE_ID = 500
        const val SYNTH_BSM_LEFT_ID = 590
        const val SYNTH_BSM_RIGHT_ID = 591

        const val SOURCE_CAN_STOCK_ICON = "can_stock_icon"
        const val SOURCE_CAN_BSM = "can_bsm"

        private val VALID_CONCRETE_KINDS = setOf("car", "truck", "motorcycle", "bicycle", "person", "cone")
    }
}
