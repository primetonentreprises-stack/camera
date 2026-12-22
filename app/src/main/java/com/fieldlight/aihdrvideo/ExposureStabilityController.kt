package com.fieldlight.aihdrvideo

import androidx.camera.core.Camera
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Chooses an exposure level from -2 (darker) to 3 (brighter), in steps of about
 * a third of a stop. Bright skies are protected first; the video engine then
 * lifts the darker areas, because detail lost to white can never be recovered.
 *
 * Every rule for brightening asks what the frame would look like after the
 * change. Without that, darkening removes the clipping that caused it, the
 * change is undone, the clipping returns, and brightness pulses on video.
 */
internal class ExposureDecision(cameraStepEv: Double) {
    /** How many of the camera's own steps make up one level. */
    val stepsPerLevel: Int = max(1, (TARGET_EV / cameraStepEv.coerceAtLeast(0.01)).roundToInt())

    // Approximate change in displayed brightness caused by one level.
    private val levelGain = 2.0.pow((stepsPerLevel * cameraStepEv).coerceIn(0.05, 1.0) / 2.2)

    /** Luma that would reach [NEAR_CLIP] if exposure rose by one level, less a margin. */
    val wouldClipLuma: Int = (BLACK + (NEAR_CLIP - BLACK) / levelGain - 5.0).toInt()

    fun level(
        current: Int, centerMean: Double, sceneMean: Double, nearClip: Double, wouldClip: Double
    ): Int {
        // Mean the centre would have at the neutral level.
        val neutralMean = neutralMean(centerMean, current)
        return when {
            // Too dark for the subject to be worth protecting the sky this much.
            current < 0 && neutralMean < DARKEST[-current] * 0.8 -> current + 1
            current > MIN_LEVEL && current <= 0 && nearClip > 0.05 &&
                neutralMean > DARKEST[1 - current] -> current - 1
            current < 0 && wouldClip < 0.03 -> current + 1
            current > 0 && nearClip > 0.06 -> current - 1
            // Higher levels are only for rooms and evenings that are dim all over.
            current > 1 && (neutralMean(sceneMean, current) > DIM_SCENE + 10 ||
                neutralMean > DARK_SUBJECT + 8) -> current - 1
            current in 1 until MAX_LEVEL && neutralMean < DARK_SUBJECT &&
                neutralMean(sceneMean, current) < DIM_SCENE && wouldClip < 0.04 -> current + 1
            current == 1 && neutralMean > DARK_SUBJECT + 8 -> 0
            current == 0 && neutralMean < DARK_SUBJECT && wouldClip < 0.04 -> 1
            else -> current
        }
    }

    private fun neutralMean(mean: Double, current: Int): Double =
        BLACK + (mean - BLACK) * levelGain.pow(-current)

    companion object {
        private const val TARGET_EV = 1.0 / 3.0
        private const val BLACK = 16.0
        private const val DARK_SUBJECT = 90.0
        private const val DIM_SCENE = 85.0
        private const val MIN_LEVEL = -2
        private const val MAX_LEVEL = 3
        // Neutral centre brightness needed before going to level -1 and -2.
        private val DARKEST = doubleArrayOf(0.0, 62.0, 85.0)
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

    private var candidateLevel = 0
    private var candidateFrames = 0
    @Volatile private var appliedLevel = 0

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
            var sum = 0L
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
                        sum += value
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
            val level = appliedLevel
            val wanted = decision.level(
                level, centerMean, sum.toDouble() / count, nearClipFraction, wouldClipFraction
            )
            if (wanted == level) {
                candidateFrames = 0
            } else {
                if (wanted == candidateLevel) candidateFrames++
                else {
                    candidateLevel = wanted
                    candidateFrames = 1
                }
                if (candidateFrames >= 10) {
                    candidateFrames = 0
                    apply(wanted)
                }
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

    private fun apply(wanted: Int) {
        val index = (wanted * decision.stepsPerLevel)
            .coerceIn(compensationRange.lower, compensationRange.upper)
        if (!compensationInFlight.compareAndSet(false, true)) return
        try {
            val request = camera.cameraControl.setExposureCompensationIndex(index)
            request.addListener({
                try {
                    request.get()
                    appliedLevel = wanted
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
