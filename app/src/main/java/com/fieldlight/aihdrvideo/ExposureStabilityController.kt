package com.fieldlight.aihdrvideo

import androidx.camera.core.Camera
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
 * Steers the camera's exposure from the brightness map the video engine already
 * measures. A separate measuring stream would make budget phones shrink the video.
 */
internal class ExposureStabilityController(
    private val camera: Camera,
    private val mainExecutor: Executor
) {
    private val compensationInFlight = AtomicBoolean(false)
    private val compensationRange = camera.cameraInfo.exposureState.exposureCompensationRange

    private val decision = ExposureDecision(
        camera.cameraInfo.exposureState.exposureCompensationStep.toDouble()
    )

    private val histogram = IntArray(256)
    private var candidateLevel = 0
    private var candidateFrames = 0
    @Volatile private var appliedLevel = 0

    /** Called on the graphics thread for every frame. [luma] holds brightness from 0 to 255. */
    fun measure(luma: FloatArray, width: Int, height: Int) {
        histogram.fill(0)
        var sum = 0L
        var centerSum = 0L
        var centerCount = 0
        val centerX = width * 30 / 100 until width * 70 / 100
        val centerY = height * 20 / 100 until height * 80 / 100
        for (y in 0 until height) for (x in 0 until width) {
            // The rules below work in the camera's own 16 to 235 range.
            val value = (16f + luma[y * width + x] * 219f / 255f).toInt().coerceIn(0, 255)
            histogram[value]++
            sum += value
            if (x in centerX && y in centerY) {
                centerSum += value
                centerCount++
            }
        }
        val count = width * height
        val level = appliedLevel
        val wanted = decision.level(
            level,
            centerSum.toDouble() / centerCount,
            sum.toDouble() / count,
            fractionAtOrAbove(histogram, ExposureDecision.NEAR_CLIP, count),
            fractionAtOrAbove(histogram, decision.wouldClipLuma, count)
        )
        if (wanted == level) {
            candidateFrames = 0
            return
        }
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
