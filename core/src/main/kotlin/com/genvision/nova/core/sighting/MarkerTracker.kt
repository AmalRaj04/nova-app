package com.genvision.nova.core.sighting

import com.genvision.nova.core.Config

/** A marker read in one camera frame. [distanceM] is null if it could not be worked out. */
data class Detection(val markerId: Int, val distanceM: Double?)

/** A marker that is in view but further away than its "reached" distance. */
data class FarMarker(val markerId: Int, val distanceM: Double)

data class TrackResult(val reached: List<Int>, val ahead: List<FarMarker>)

/**
 * Separates markers the person has REACHED from markers that are only IN VIEW further ahead.
 *
 * A camera can read a marker many metres away. Treating that as "you are there" would announce
 * arrivals and turns far too early, which is dangerous near stairs. Only near detections go to
 * the [SightingFilter], so a far one can neither trigger guidance nor use up the cooldown.
 */
class MarkerTracker(
    private val reachM: (Int) -> Double?,
    private val near: SightingFilter,
    private val confirmFrames: Int = Config.CONFIRM_FRAMES,
    private val confirmWindowMs: Long = Config.CONFIRM_WINDOW_MS,
) {
    private val farTimes = mutableMapOf<Int, ArrayDeque<Long>>()

    /** Call once per analysed frame, also when nothing was found. */
    fun onFrame(detections: List<Detection>, nowMs: Long): TrackResult {
        val nearIds = mutableListOf<Int>()
        val ahead = mutableListOf<FarMarker>()
        for (d in detections.distinctBy { it.markerId }) {
            val limit = reachM(d.markerId) ?: continue
            val distance = d.distanceM ?: continue // unknown distance: never claim it was reached
            if (distance <= limit) {
                nearIds += d.markerId
            } else if (confirmedFar(d.markerId, nowMs)) {
                ahead += FarMarker(d.markerId, distance)
            }
        }
        return TrackResult(near.onFrame(nearIds, nowMs), ahead)
    }

    private fun confirmedFar(id: Int, nowMs: Long): Boolean {
        val times = farTimes.getOrPut(id) { ArrayDeque() }
        times.addLast(nowMs)
        while (nowMs - times.first() > confirmWindowMs) times.removeFirst()
        return times.size >= confirmFrames
    }

    fun reset() {
        farTimes.clear()
        near.reset()
    }
}
