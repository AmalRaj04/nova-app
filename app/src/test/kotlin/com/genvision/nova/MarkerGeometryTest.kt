package com.genvision.nova

import com.genvision.nova.camera.MarkerGeometry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MarkerGeometryTest {
    private val square100 = listOf(10f to 10f, 110f to 10f, 110f to 110f, 10f to 110f)

    @Test fun sideOfASquare() {
        assertEquals(100f, MarkerGeometry.sidePx(square100), 1e-3f)
    }

    @Test fun distanceComesFromTheLongestSide() {
        // 10 cm marker, focal length 950 px: 100 px wide is 0.95 m, 10 px wide is 9.5 m.
        assertEquals(0.95, MarkerGeometry.distanceM(square100, 950.0, 0.10)!!, 1e-6)
        // Seen from the side it looks narrower, but it is no further away.
        val turned = listOf(10f to 10f, 60f to 10f, 60f to 110f, 10f to 110f)
        assertEquals(0.95, MarkerGeometry.distanceM(turned, 950.0, 0.10)!!, 1e-6)
    }

    @Test fun distanceIsUnknownWithoutCornersLensOrSize() {
        assertEquals(null, MarkerGeometry.distanceM(emptyList(), 950.0, 0.10))
        assertEquals(null, MarkerGeometry.distanceM(square100, 0.0, 0.10))
        assertEquals(null, MarkerGeometry.distanceM(square100, 950.0, 0.0))
    }

    @Test fun focalLengthFollowsTheSideThatIsNotCut() {
        // A 4:3 sensor (6.4 x 4.8 mm) giving a 16:9 image: full width is used, so width sets the scale.
        assertEquals(1000.0, MarkerGeometry.focalPx(5f, 6.4f, 4.8f, 1280, 720)!!, 1e-3)
        // A square image from the same sensor uses the full height.
        assertEquals(750.0, MarkerGeometry.focalPx(5f, 6.4f, 4.8f, 720, 720)!!, 1e-3)
        assertEquals(null, MarkerGeometry.focalPx(0f, 6.4f, 4.8f, 1280, 720))
    }

    @Test fun limitOfZeroMeansNoLimit() {
        assertTrue(MarkerGeometry.bigEnough(square100, 0))
        assertTrue(MarkerGeometry.bigEnough(listOf(0f to 0f, 1f to 0f, 1f to 1f, 0f to 1f), 0))
    }

    @Test fun smallMarkerIsRejectedWhenALimitIsSet() {
        assertTrue(MarkerGeometry.bigEnough(square100, 100))
        assertFalse(MarkerGeometry.bigEnough(square100, 101))
    }

    @Test fun wrongNumberOfCornersHasNoSide() {
        assertEquals(0f, MarkerGeometry.sidePx(listOf(0f to 0f, 1f to 1f)))
    }

    // A 640 x 480 image shown in a 300 x 300 view: scale 0.46875, bars above and below.
    @Test fun upright_fitsAndCentres() {
        val (x, y) = MarkerGeometry.toView(0f, 0f, 640, 480, 0, 300f, 300f)
        assertEquals(0f, x, 1e-3f)
        assertEquals(37.5f, y, 1e-3f)
        val (x2, y2) = MarkerGeometry.toView(640f, 480f, 640, 480, 0, 300f, 300f)
        assertEquals(300f, x2, 1e-3f)
        assertEquals(262.5f, y2, 1e-3f)
    }

    // Rotated 90 degrees clockwise the image is 480 wide and 640 tall.
    @Test fun rotated90_swapsAxes() {
        // Image top-left (0,0) ends up at the top-right of the upright image.
        val (x, y) = MarkerGeometry.toView(0f, 0f, 640, 480, 90, 480f, 640f)
        assertEquals(480f, x, 1e-3f)
        assertEquals(0f, y, 1e-3f)
        // Image bottom-left (0,480) ends up at the top-left.
        val (x2, y2) = MarkerGeometry.toView(0f, 480f, 640, 480, 90, 480f, 640f)
        assertEquals(0f, x2, 1e-3f)
        assertEquals(0f, y2, 1e-3f)
    }

    @Test fun rotated180_flipsBothAxes() {
        val (x, y) = MarkerGeometry.toView(0f, 0f, 640, 480, 180, 640f, 480f)
        assertEquals(640f, x, 1e-3f)
        assertEquals(480f, y, 1e-3f)
    }

    @Test fun rotated270_isTheOppositeTurn() {
        // Image top-left (0,0) ends up at the bottom-left of the upright image.
        val (x, y) = MarkerGeometry.toView(0f, 0f, 640, 480, 270, 480f, 640f)
        assertEquals(0f, x, 1e-3f)
        assertEquals(640f, y, 1e-3f)
    }
}
