package com.fieldlight.aihdrvideo

import androidx.camera.core.Camera
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow

/**
 * Decides which way exposure should be nudged: -1 darker, 0 neutral, 1 brighter.
 *
 * Every rule for brightening the picture asks what the frame would look like
 * after the change. Without that, darkening removes the clipping that caused it,
 * the change is undone, the clipping returns, and brightness pulses on video.
 */
internal class ExposureDecision(stepEv: Double) {
    // Approximate change in displayed brightness caused by one step.
    private val stepGain = 2.0.pow(stepEv.coerceIn(0.05, 1.0) / 2.2)

    /** Luma that would reach [NEAR_CLIP] if exposure rose by one step, less a margin. */
    val wouldClipLuma: Int =
        (BLACK + (NEAR_CLIP - BLACK) / stepGain - 5.0).toInt()

    private val releaseLiftMean = BLACK + (DARK_SUBJECT - BLACK) * stepGain + 8.0

    fun direction(
        current: Int,
        centerMean: Double,
        nearClipFraction: Double,
        wouldClipFraction: Double
    ): Int = when {
        current < 0 -> if (wouldClipFraction < 0.08) 0 else -1
        current > 0 -> if (nearClipFraction > 0.10 || centerMean > releaseLiftMean) 0 else 1
        nearClipFraction > 0.10 -> -1
        centerMean < DARK_SUBJECT && wouldClipFraction < 0.06 -> 1
        else -> 0
    }

    companion object {
        private const val BLACK = 16.0
        private const val DARK_SUBJECT = 100.0
        // Video-range YUV commonly tops out near 235, not 255.
        const val NEAR_CLIP = 230
    }
}

/**
 * Exposure controller for 8-bit YUV preview frames. Android YUV luma is normally
 * video-range (16..235), so highlight detection is performed in that range.
 * Separately meters the central subject area and global highlight clipping.
 */
internal class ExposureStabilityController(
    private val camera: Camera,
    private val mainExecutor: Executor
) : ImageAnalysis.Analyzer {

    private val compensationInFlight = AtomicBoolean(false)
    private val compensationRange = camera.cameraInfo.exposureState.exposureCompensationRange

    private val decision = ExposureDecision(
        camera.cameraInfo.exposureState.exposureCompensationStep.toDouble()
    )

    private var candidateCompensation = 0
    private var candidateFrames = 0
    @Volatile private var currentCompensation = 0

    override fun analyze(image: ImageProxy) {
        try {
            if (image.planes.isEmpty()) return
            val plane = image.planes[0]
            val bytes = plane.buffer.duplicate()
            val base = bytes.position()
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val histogram = IntArray(256)
            var centerSum = 0L
            var centerCount = 0
            var count = 0

            // Sample almost the full image, including sky and shaded foreground.
            val left = image.width / 32
            val right = image.width * 31 / 32
            val top = image.height / 32
            val bottom = image.height * 31 / 32
            val centerLeft = image.width * 30 / 100
            val centerRight = image.width * 70 / 100
            val centerTop = image.height * 20 / 100
            val centerBottom = image.height * 80 / 100
            var y = top
            while (y < bottom) {
                var x = left
                while (x < right) {
                    val index = base + y * rowStride + x * pixelStride
                    if (index >= base && index < bytes.limit()) {
                        val value = (bytes.get(index).toInt() and 0xFF).coerceIn(0, 255)
                        histogram[value]++
                        count++
                        if (x in centerLeft until centerRight && y in centerTop until centerBottom) {
                            centerSum += value
                            centerCount++
                        }
                    }
                    x += 8
                }
                y += 8
            }
            if (count == 0) return

            val centerMean = if (centerCount > 0) centerSum.toDouble() / centerCount else 110.0
            val nearClipFraction = fractionAtOrAbove(histogram, ExposureDecision.NEAR_CLIP, count)
            val wouldClipFraction = fractionAtOrAbove(histogram, decision.wouldClipLuma, count)
            val desiredCompensation = decision.direction(
                currentCompensation, centerMean, nearClipFraction, wouldClipFraction
            ).coerceIn(compensationRange.lower, compensationRange.upper)

            if (desiredCompensation != currentCompensation) {
                if (desiredCompensation == candidateCompensation) candidateFrames++
                else {
                    candidateCompensation = desiredCompensation
                    candidateFrames = 1
                }
                if (candidateFrames >= 8) {
                    candidateFrames = 0
                    applyExposureCompensation(desiredCompensation)
                }
            } else {
                candidateFrames = 0
            }

        } finally {
            image.close()
        }
    }

    private fun fractionAtOrAbove(histogram: IntArray, luma: Int, count: Int): Double {
        var total = 0
        for (value in luma..255) total += histogram[value]
        return total.toDouble() / count
    }

    private fun applyExposureCompensation(index: Int) {
        if (!compensationInFlight.compareAndSet(false, true)) return
        try {
            val request = camera.cameraControl.setExposureCompensationIndex(index)
            request.addListener({
                try {
                    request.get()
                    currentCompensation = index
                } catch (_: Exception) {
                    // Rejected or cancelled: the camera kept its previous setting.
                }
                compensationInFlight.set(false)
            }, mainExecutor)
        } catch (_: Exception) {
            compensationInFlight.set(false)
        }
    }

}
