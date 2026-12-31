package com.genvision.nova.camera

import android.hardware.camera2.CameraCharacteristics
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import com.genvision.nova.core.Config
import kotlin.math.max

/** What the phone says about its lens, needed to turn a marker's size in pixels into metres. */
class CameraLens(private val focalMm: Float, private val sensorWidthMm: Float, private val sensorHeightMm: Float) {

    /** False if the phone did not report its lens, so a typical value is used and distances are rougher. */
    val known: Boolean get() = MarkerGeometry.focalPx(focalMm, sensorWidthMm, sensorHeightMm, 1, 1) != null

    fun focalPx(imageWidth: Int, imageHeight: Int): Double =
        MarkerGeometry.focalPx(focalMm, sensorWidthMm, sensorHeightMm, imageWidth, imageHeight)
            ?: (Config.FALLBACK_FOCAL_RATIO * max(imageWidth, imageHeight))

    companion object {
        val UNKNOWN = CameraLens(0f, 0f, 0f)

        @OptIn(ExperimentalCamera2Interop::class)
        fun of(info: CameraInfo): CameraLens = try {
            val camera = Camera2CameraInfo.from(info)
            val focal = camera.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val size = camera.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val all = camera.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val used = camera.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (focal == null || size == null) UNKNOWN
            else if (all == null || used == null || all.width <= 0 || all.height <= 0) CameraLens(focal, size.width, size.height)
            // The physical size covers every pixel; pictures come only from the active ones.
            else CameraLens(focal, size.width * used.width() / all.width, size.height * used.height() / all.height)
        } catch (_: Exception) {
            UNKNOWN
        }
    }
}
