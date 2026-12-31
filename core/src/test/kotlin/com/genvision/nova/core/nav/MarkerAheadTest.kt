package com.genvision.nova.core.nav

import com.genvision.nova.core.TestData
import com.genvision.nova.core.data.LoadResult
import com.genvision.nova.core.sighting.FarMarker
import com.genvision.nova.core.speech.Phrases
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Row 23 of the state table: a marker is in view but still too far away to count as reached. */
class MarkerAheadTest {
    private val clock = FakeClock()
    private val machine = NavigationMachine(clock)

    private fun List<Action>.speaks() = filterIsInstance<Action.Speak>()
    private fun List<Action>.texts() = speaks().map { it.text }
    private fun ahead(vararg m: Pair<Int, Double>) =
        machine.handle(NavEvent.MarkersAhead(m.map { FarMarker(it.first, it.second) }))
    private fun sight(id: Int) = machine.handle(NavEvent.Sighting(id))
    private fun choose(dest: String) {
        machine.handle(NavEvent.DataLoaded(LoadResult.Success(TestData.loaded)))
        machine.handle(NavEvent.DestinationChosen(dest, true))
    }

    @Test fun farDestinationIsAheadNotArrived() {
        choose("D11"); sight(7)
        val a = ahead(8 to 5.6)
        assertEquals(listOf("D11 is ahead, about 8 steps."), a.texts())
        assertTrue(a.speaks().none { it.interrupt }) // must not cut off the turn instruction
        assertEquals(NavState.GUIDING, machine.state)
        assertEquals("WALK_FD", machine.currentNodeId)
        assertEquals(listOf("You have arrived. D11 is on your right."), sight(8).texts())
        assertEquals(NavState.ARRIVED, machine.state)
    }

    @Test fun stairsMarkerAheadGivesNoStepCountAndNoTurn() {
        choose("D13"); sight(2)
        assertEquals(listOf("The top of the main stairs is ahead."), ahead(4 to 4.3).texts())
        // The real instruction still comes once the person is there.
        assertEquals(listOf("You are at the top of the main stairs. Turn right. Walk about 8 steps."), sight(4).texts())
    }

    @Test fun saidOncePerPlace() {
        choose("D13"); sight(7)
        assertEquals(1, ahead(8 to 7.0).texts().size)
        assertEquals(emptyList(), ahead(8 to 6.0).texts())
        sight(8)
        assertEquals(listOf("D12 is ahead, about 10 steps."), ahead(9 to 7.0).texts())
    }

    @Test fun onlyTheNextPlaceCounts() {
        choose("D13"); sight(7)
        assertEquals(emptyList(), ahead(9 to 7.0, 10 to 8.0).texts()) // beyond the next one
        assertEquals(emptyList(), ahead(6 to 5.0).texts())            // already passed
        assertEquals(listOf("D11 is ahead, about 7 steps."), ahead(9 to 8.0, 8 to 5.0).texts())
    }

    @Test fun beforeTheFirstMarkerTheNearestUsefulOneIsAnnounced() {
        choose("D11")
        assertEquals(emptyList(), ahead(10 to 4.0).texts()) // D13 does not lead to D11
        assertEquals(listOf("The entrance is ahead, about 7 steps."), ahead(0 to 5.0, 1 to 5.4).texts())
        assertEquals(NavState.WAITING, machine.state)
        assertEquals(null, machine.currentNodeId)
    }

    @Test fun repeatStillGivesTheInstruction() {
        choose("D11")
        val instruction = sight(7).texts()
        ahead(8 to 5.0)
        assertEquals(instruction, machine.handle(NavEvent.RepeatPressed).texts())
    }

    @Test fun reminderIsReplacedWhileTheMarkerIsInView() {
        choose("D11"); sight(7)
        ahead(8 to 7.0)
        clock.now += 11_900; ahead(8 to 4.2)
        clock.now += 100
        assertEquals(listOf("D11 is ahead, about 6 steps."), machine.handle(NavEvent.Tick).texts())
        // Lost from view: the normal reminder comes back.
        clock.now += 12_000
        assertEquals(listOf(Phrases.NO_MARKER_REMINDER), machine.handle(NavEvent.Tick).texts())
    }

    @Test fun nothingIsSaidWhenNotGuiding() {
        machine.handle(NavEvent.DataLoaded(LoadResult.Success(TestData.loaded)))
        assertEquals(emptyList(), ahead(8 to 5.0))
    }
}
