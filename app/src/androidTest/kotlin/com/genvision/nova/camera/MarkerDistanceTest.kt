package com.genvision.nova.camera

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.genvision.nova.core.data.LoadResult
import com.genvision.nova.core.data.MapLoader
import com.genvision.nova.core.nav.Action
import com.genvision.nova.core.nav.Clock
import com.genvision.nova.core.nav.NavEvent
import com.genvision.nova.core.nav.NavState
import com.genvision.nova.core.nav.NavigationMachine
import com.genvision.nova.core.sighting.Detection
import com.genvision.nova.core.sighting.MarkerTracker
import com.genvision.nova.core.sighting.SightingFilter
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.Objdetect
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A far marker must not count as reached. Uses the app's real files, detector, tracker and state
 * machine with drawn 1280 x 720 pictures of a marker at a chosen distance (not a real camera).
 */
@RunWith(AndroidJUnit4::class)
class MarkerDistanceTest {
    private val focalPx = 950.0
    private val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
    private fun read(name: String) = assets.open(name).bufferedReader().use { it.readText() }
    private val data = MapLoader.load(read("map.json"), read("markers.json")) as LoadResult.Success
    private val sizeM = data.data.markers.meta.markerSizeCm / 100
    private val detector = ArucoMarkerDetector({ data.data.markers.meta.dictionary })

    private fun picture(id: Int, metres: Double): GrayFrame {
        check(OpenCVLoader.initLocal())
        val marker = Mat()
        Objdetect.generateImageMarker(Objdetect.getPredefinedDictionary(Objdetect.DICT_4X4_50), id, 600, marker, 1)
        val page = Mat()
        Core.copyMakeBorder(marker, page, 150, 150, 150, 150, Core.BORDER_CONSTANT, Scalar(255.0))
        val side = (focalPx * sizeM * 1.5 / metres).roundToInt()
        val small = Mat()
        Imgproc.resize(page, small, Size(side.toDouble(), side.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        val frame = Mat(720, 1280, CvType.CV_8UC1, Scalar(150.0))
        small.copyTo(frame.submat(Rect(640 - side / 2, 360 - side / 2, side, side)))
        Imgproc.GaussianBlur(frame, frame, Size(0.0, 0.0), 0.5)
        val bytes = ByteArray(1280 * 720)
        frame.get(0, 0, bytes)
        return GrayFrame(1280, 720, bytes)
    }

    private fun detect(id: Int, metres: Double) = detector.detect(picture(id, metres))
        .map { Detection(it.id, MarkerGeometry.distanceM(it.corners, focalPx, sizeM)) }

    /** Shows the markers one after another and returns the end state and everything spoken. */
    private fun walk(destination: String, vararg seen: Pair<Int, Double>): Pair<NavState, List<String>> {
        var now = 0L
        val machine = NavigationMachine(object : Clock { override fun nowMs() = now })
        machine.handle(NavEvent.DataLoaded(data))
        machine.handle(NavEvent.DestinationChosen(destination, true))
        val nodes = data.data.markers.markers.associate { it.id to it.nodeId }
        val tracker = MarkerTracker(data.data.markers::reachM, SightingFilter({ nodes[it] }))
        val spoken = mutableListOf<String>()
        fun send(e: NavEvent) { spoken += machine.handle(e).filterIsInstance<Action.Speak>().map { it.text } }
        for ((id, metres) in seen) {
            repeat(3) {
                now += 150
                val r = tracker.onFrame(detect(id, metres), now)
                r.reached.forEach { send(NavEvent.Sighting(it)) }
                if (r.ahead.isNotEmpty()) send(NavEvent.MarkersAhead(r.ahead))
            }
            now += 2_000
        }
        return machine.state to spoken
    }

    @Test fun distanceIsCloseToTheTruth() {
        for (m in listOf(0.8, 1.0, 2.0, 3.0, 4.0)) {
            val d = detect(8, m).single().distanceM!!
            assertTrue(abs(d - m) <= 0.1 * m, "$m m was measured as $d m")
        }
    }

    @Test fun farDestinationMarkerDoesNotArrive() {
        // Far away the marker is only a few pixels wide, so some distances cannot be read. Silence is
        // fine there; "You have arrived" never is.
        for (m in (35..90).map { it / 10.0 }) {
            val (state, spoken) = walk("D11", 8 to m)
            assertEquals(NavState.WAITING, state, "at $m m: $spoken")
            assertTrue(spoken.all { it.startsWith("D11 is ahead, about") }, "at $m m: $spoken")
        }
        // Close enough to be read every time, but still too far to be reached.
        assertEquals(1, walk("D11", 8 to 4.0).second.size)
    }

    @Test fun walkingUpToTheDestinationArrivesOnce() {
        val (state, spoken) = walk("D11", 8 to 6.0, 8 to 4.0, 8 to 2.0)
        assertEquals(NavState.ARRIVED, state)
        assertEquals(listOf("D11 is ahead, about 10 steps.", "You have arrived. D11 is on your right."), spoken)
    }

    @Test fun topOfStairsTurnIsNotSpokenFromTheLanding() {
        val (_, spoken) = walk("D13", 2 to 0.8, 4 to 4.3, 4 to 2.0, 4 to 0.8)
        assertEquals(
            listOf(
                "You are at the stairs landing. Walk straight about 2 steps. Then climb 10 steps up.",
                "The top of the main stairs is ahead.",
                "You are at the top of the main stairs. Turn right. Walk about 8 steps.",
            ),
            spoken,
        )
    }
}
