package com.genvision.nova.core.sighting

import com.genvision.nova.core.TestData
import kotlin.test.Test
import kotlin.test.assertEquals

class MarkerTrackerTest {
    private val markers = TestData.loaded.markers
    private val nodes = markers.markers.associate { it.id to it.nodeId }
    private fun tracker() = MarkerTracker(markers::reachM, SightingFilter({ nodes[it] }))

    /** Two frames 150 ms apart with marker [id] at [metres]; returns the second result. */
    private fun MarkerTracker.see(id: Int, metres: Double?, at: Long): TrackResult {
        onFrame(listOf(Detection(id, metres)), at)
        return onFrame(listOf(Detection(id, metres)), at + 150)
    }

    @Test fun nearMarkerIsReached() {
        assertEquals(TrackResult(listOf(8), emptyList()), tracker().see(8, 2.5, 0))
    }

    @Test fun exactlyAtTheLimitIsReached() {
        assertEquals(listOf(8), tracker().see(8, 3.0, 0).reached)
        assertEquals(emptyList(), tracker().see(8, 3.01, 0).reached)
    }

    @Test fun farMarkerIsOnlyAhead() {
        assertEquals(TrackResult(emptyList(), listOf(FarMarker(8, 7.9))), tracker().see(8, 7.9, 0))
    }

    @Test fun stairsMarkerNeedsToBeMuchNearer() {
        assertEquals(emptyList(), tracker().see(4, 2.0, 0).reached)
        assertEquals(listOf(4), tracker().see(4, 0.9, 0).reached)
    }

    @Test fun farSightingDoesNotUseUpTheCooldown() {
        val t = tracker()
        t.see(8, 7.0, 0)
        assertEquals(listOf(8), t.see(8, 2.0, 1000).reached)
    }

    @Test fun oneNearAndOneFarFrameIsNotReached() {
        val t = tracker()
        t.onFrame(listOf(Detection(8, 3.2)), 0)
        assertEquals(TrackResult(emptyList(), emptyList()), t.onFrame(listOf(Detection(8, 2.9)), 150))
    }

    @Test fun singleFarFrameSaysNothing() {
        assertEquals(TrackResult(emptyList(), emptyList()), tracker().onFrame(listOf(Detection(8, 7.0)), 0))
    }

    @Test fun unknownDistanceIsNeverReached() {
        assertEquals(TrackResult(emptyList(), emptyList()), tracker().see(8, null, 0))
    }

    @Test fun unknownMarkerIsIgnored() {
        assertEquals(TrackResult(emptyList(), emptyList()), tracker().see(42, 1.0, 0))
    }
}
