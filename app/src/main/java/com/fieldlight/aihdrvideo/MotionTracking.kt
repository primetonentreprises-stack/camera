package com.fieldlight.aihdrvideo

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Movement from this frame to the previous one, in small-map pixels about the centre. */
internal class Motion(
    val x: Float,
    val y: Float,
    val rotation: Float,
    val scale: Float,
    val reliable: Boolean,
    /** How much brighter the same objects became since the previous frame; 0 is unchanged. */
    val brighter: Float = 0f
) {
    companion object {
        val NONE = Motion(0f, 0f, 0f, 0f, false)
    }
}

/**
 * Measures how the camera moved between two small brightness images, using the
 * processor. Coarse-to-fine least squares; areas that disagree with the rest
 * (people, cars) are given little weight, so they do not steer the result.
 */
internal class MotionEstimator(private val width: Int, private val height: Int) {
    private val halfWidth = width / 2
    private val halfHeight = height / 2
    private var current = FloatArray(width * height)
    private var previous = FloatArray(width * height)
    private var currentHalf = FloatArray(halfWidth * halfHeight)
    private var previousHalf = FloatArray(halfWidth * halfHeight)
    private var hasPrevious = false

    private val normal = DoubleArray(UNKNOWNS * (UNKNOWNS + 1))
    private val step = DoubleArray(UNKNOWNS)
    private val warp = DoubleArray(4) // x, y, rotation, scale
    private var offset = 0.0 // brightness change, so an exposure jump does not break tracking
    private val changes = IntArray(CHANGE_BINS)
    private var residual = 0.0
    private var agreeingShare = 0.0

    fun reset() {
        hasPrevious = false
    }

    /** [luma] holds brightness from 0 to 255, one value per small-map pixel. */
    fun estimate(luma: FloatArray): Motion {
        val oldest = previous; previous = current; current = oldest
        val oldestHalf = previousHalf; previousHalf = currentHalf; currentHalf = oldestHalf
        System.arraycopy(luma, 0, current, 0, width * height)
        for (y in 0 until halfHeight) for (x in 0 until halfWidth) {
            val i = 2 * y * width + 2 * x
            currentHalf[y * halfWidth + x] =
                0.25f * (current[i] + current[i + 1] + current[i + width] + current[i + width + 1])
        }
        if (!hasPrevious) {
            hasPrevious = true
            return Motion.NONE
        }

        warp.fill(0.0)
        offset = 0.0
        var spread = 60.0
        for (round in 0 until 7) {
            if (!refine(currentHalf, previousHalf, halfWidth, halfHeight, 1, spread)) return Motion.NONE
            spread = max(12.0, residual * 3.5)
            if (round > 1 && settled()) break
        }
        warp[0] *= 2.0
        warp[1] *= 2.0
        for (round in 0 until 4) {
            if (!refine(current, previous, width, height, 2, spread)) return Motion.NONE
            spread = max(10.0, residual * 3.0)
            if (round > 0 && settled()) break
        }
        val plausible = abs(warp[0]) < width * 0.2 && abs(warp[1]) < height * 0.2 &&
            abs(warp[2]) < 0.12 && abs(warp[3]) < 0.12 && agreeingShare > 0.5
        if (!plausible) return Motion.NONE
        return Motion(
            warp[0].toFloat(), warp[1].toFloat(), warp[2].toFloat(), warp[3].toFloat(), true, brightnessChange()
        )
    }

    /**
     * Compares lined-up pixels and takes the middle answer, so moving objects do
     * not count. Measured on the same curve the shader uses to undo it.
     */
    private fun brightnessChange(): Float {
        changes.fill(0)
        var count = 0
        val centerX = (width - 1) / 2f
        val centerY = (height - 1) / 2f
        val a = (1.0 + warp[3]).toFloat()
        val b = warp[2].toFloat()
        for (y in 2 until height - 2 step 3) for (x in 2 until width - 2 step 3) {
            val px = x - centerX
            val py = y - centerY
            val sx = (a * px - b * py + warp[0].toFloat() + centerX).roundToInt()
            val sy = (b * px + a * py + warp[1].toFloat() + centerY).roundToInt()
            if (sx < 0 || sy < 0 || sx >= width || sy >= height) continue
            val now = current[y * width + x] / 255f
            val before = previous[sy * width + sx] / 255f
            if (now < 0.08f || before < 0.08f || now > 0.94f || before > 0.94f) continue
            val change = ln(now * (1f - before) / (before * (1f - now)))
            changes[((change + CHANGE_RANGE) / (2 * CHANGE_RANGE) * CHANGE_BINS).toInt().coerceIn(0, CHANGE_BINS - 1)]++
            count++
        }
        if (count < 150) return 0f
        var seen = 0
        for (i in changes.indices) {
            if (2 * (seen + changes[i]) >= count) {
                val within = (count / 2f - seen) / changes[i]
                return (i + within) / CHANGE_BINS * 2 * CHANGE_RANGE - CHANGE_RANGE
            }
            seen += changes[i]
        }
        return 0f
    }

    private fun refine(
        now: FloatArray, before: FloatArray, w: Int, h: Int, stride: Int, spread: Double
    ): Boolean {
        val centerX = (w - 1) / 2f
        val centerY = (h - 1) / 2f
        val a = (1.0 + warp[3]).toFloat()
        val b = warp[2].toFloat()
        val tx = warp[0].toFloat() + centerX
        val ty = warp[1].toFloat() + centerY
        val inverse = (1.0 / spread).toFloat()
        val lighter = offset.toFloat()
        // Running totals in local variables: this loop is the heaviest work on the processor.
        var n00 = 0f; var n01 = 0f; var n02 = 0f; var n03 = 0f; var n04 = 0f; var n05 = 0f
        var n11 = 0f; var n12 = 0f; var n13 = 0f; var n14 = 0f; var n15 = 0f
        var n22 = 0f; var n23 = 0f; var n24 = 0f; var n25 = 0f
        var n33 = 0f; var n34 = 0f; var n35 = 0f; var n44 = 0f; var n45 = 0f
        var absolute = 0f
        var agreeing = 0
        var count = 0
        var y = 1
        while (y < h - 1) {
            val py = (y - centerY) * UNIT
            var x = 1
            while (x < w - 1) {
                val px = (x - centerX) * UNIT
                val sx = (a * px - b * py) * PER_UNIT + tx
                val sy = (b * px + a * py) * PER_UNIT + ty
                val ix = sx.toInt()
                val iy = sy.toInt()
                if (sx >= 0f && sy >= 0f && ix < w - 1 && iy < h - 1) {
                    val i = y * w + x
                    val here = now[i]
                    val gx = 0.5f * (now[i + 1] - now[i - 1])
                    val gy = 0.5f * (now[i + w] - now[i - w])
                    val fx = sx - ix
                    val j = iy * w + ix
                    val topLeft = before[j]
                    val bottomLeft = before[j + w]
                    val top = topLeft + fx * (before[j + 1] - topLeft)
                    val bottom = bottomLeft + fx * (before[j + w + 1] - bottomLeft)
                    val error = here - lighter - (top + (sy - iy) * (bottom - top))
                    val size = if (error < 0f) -error else error
                    val ratio = error * inverse
                    val inlier = 1f - ratio * ratio
                    if (inlier > 0f) {
                        val weight = inlier * inlier
                        val turn = px * gy - py * gx
                        val grow = px * gx + py * gy
                        val wx = weight * gx
                        val wy = weight * gy
                        val wt = weight * turn
                        val wg = weight * grow
                        n00 += wx * gx; n01 += wx * gy; n02 += wx * turn; n03 += wx * grow; n04 += wx; n05 += wx * error
                        n11 += wy * gy; n12 += wy * turn; n13 += wy * grow; n14 += wy; n15 += wy * error
                        n22 += wt * turn; n23 += wt * grow; n24 += wt; n25 += wt * error
                        n33 += wg * grow; n34 += wg; n35 += wg * error
                        n44 += weight; n45 += weight * error
                    }
                    absolute += if (size < 60f) size else 60f
                    if (size < 14f) agreeing++
                    count++
                }
                x += stride
            }
            y += stride
        }
        if (count < w * h / (4 * stride * stride)) return false
        residual = (absolute / count).toDouble()
        agreeingShare = agreeing.toDouble() / count
        val n = normal
        n[0] = n00.toDouble(); n[1] = n01.toDouble(); n[2] = n02.toDouble()
        n[3] = n03.toDouble(); n[4] = n04.toDouble(); n[5] = n05.toDouble()
        n[7] = n11.toDouble(); n[8] = n12.toDouble(); n[9] = n13.toDouble()
        n[10] = n14.toDouble(); n[11] = n15.toDouble()
        n[14] = n22.toDouble(); n[15] = n23.toDouble(); n[16] = n24.toDouble(); n[17] = n25.toDouble()
        n[21] = n33.toDouble(); n[22] = n34.toDouble(); n[23] = n35.toDouble()
        n[28] = n44.toDouble(); n[29] = n45.toDouble()
        // Too little texture (a blank wall, darkness) to say anything.
        if (n[0] < count * 0.15 || n[7] < count * 0.15) return false
        if (!solve()) return false
        warp[0] += step[0]
        warp[1] += step[1]
        // Turning and growing were solved per UNIT to keep the numbers balanced.
        warp[2] += step[2] * UNIT
        warp[3] += step[3] * UNIT
        offset += step[4]
        return true
    }

    /** True once another round would move the answer by almost nothing. */
    private fun settled(): Boolean =
        abs(step[0]) < 0.01 && abs(step[1]) < 0.01 && abs(step[2]) < 0.01

    /** Fifth unknown is an overall brightness change, so exposure changes are not read as motion. */
    private fun solve(): Boolean {
        val n = normal
        val row = UNKNOWNS + 1
        for (i in 1 until UNKNOWNS) for (j in 0 until i) n[i * row + j] = n[j * row + i]
        for (i in 0 until UNKNOWNS) {
            val pivot = n[i * row + i]
            if (abs(pivot) < 1e-6) return false
            for (k in i + 1 until UNKNOWNS) {
                val factor = n[k * row + i] / pivot
                for (j in i..UNKNOWNS) n[k * row + j] -= factor * n[i * row + j]
            }
        }
        for (i in UNKNOWNS - 1 downTo 0) {
            var value = n[i * row + UNKNOWNS]
            for (j in i + 1 until UNKNOWNS) value -= n[i * row + j] * step[j]
            step[i] = value / n[i * row + i]
        }
        return true
    }

    private companion object {
        const val UNKNOWNS = 5
        const val UNIT = 1f / 32f
        const val PER_UNIT = 32f
        const val CHANGE_BINS = 512
        const val CHANGE_RANGE = 1.5f
    }
}

/**
 * Turns shaky movement into a smooth path and says how far each frame must be
 * shifted to follow it. Never asks for pixels outside the frame.
 */
internal class Stabilizer(private val width: Float, private val height: Float) {
    private val path = FloatArray(3)
    private val smooth = FloatArray(3)
    private val recentSpeed = FloatArray(3)
    private val steadySpeed = FloatArray(3)

    var shiftX = 0f; private set
    var shiftY = 0f; private set
    var rotation = 0f; private set
    /** 1 shows the whole frame; higher leaves spare edges to move within. */
    var zoom = 1f; private set

    fun reset(active: Boolean) {
        path.fill(0f); smooth.fill(0f); recentSpeed.fill(0f); steadySpeed.fill(0f)
        shiftX = 0f; shiftY = 0f; rotation = 0f
        zoom = if (active) FULL_ZOOM else 1f
    }

    fun update(motion: Motion, active: Boolean) {
        val target = if (active) FULL_ZOOM else 1f
        zoom += (target - zoom).coerceIn(-0.004f, 0.004f)

        advance(0, motion.x)
        advance(1, motion.y)
        advance(2, motion.rotation)
        val maxTurn = MAX_TURN * (zoom - 1f) / (FULL_ZOOM - 1f)
        follow(2, maxTurn)
        rotation = (smooth[2] - path[2]).coerceIn(-maxTurn, maxTurn)
        val c = cos(rotation)
        val s = abs(sin(rotation))
        val limitX = max(0f, width / 2 - (width / 2 * c + height / 2 * s) / zoom)
        val limitY = max(0f, height / 2 - (height / 2 * c + width / 2 * s) / zoom)
        follow(0, limitX)
        follow(1, limitY)
        shiftX = (smooth[0] - path[0]).coerceIn(-limitX, limitX)
        shiftY = (smooth[1] - path[1]).coerceIn(-limitY, limitY)
        smooth[0] = path[0] + shiftX
        smooth[1] = path[1] + shiftY
        smooth[2] = path[2] + rotation
        // Keep numbers small on long recordings.
        for (i in 0 until 3) {
            smooth[i] -= path[i]
            path[i] = 0f
        }
    }

    /** Learns the steady speed of a pan, so the smooth path keeps up with it. */
    private fun advance(axis: Int, moved: Float) {
        path[axis] += moved
        recentSpeed[axis] += 0.2f * (moved - recentSpeed[axis])
        steadySpeed[axis] += 0.2f * (recentSpeed[axis] - steadySpeed[axis])
        smooth[axis] += steadySpeed[axis]
    }

    /** Drifts back to centre slowly, and more firmly near the limit. */
    private fun follow(axis: Int, limit: Float) {
        val used = if (limit > 0f) min(1f, abs(smooth[axis] - path[axis]) / limit) else 1f
        val pull = 0.05f + 0.1f * used * used * used * used
        smooth[axis] += pull * (path[axis] - smooth[axis])
    }

    private companion object {
        const val FULL_ZOOM = 1.12f
        const val MAX_TURN = 0.02f
    }
}

/**
 * Spreads sudden exposure swings over about a second. Turning toward the sun
 * makes phone cameras darken in a jolt and often overshoot; this cancels the
 * jolt and then lets go of the correction gradually.
 */
internal class ExposureSmoother {
    private var correction = 0f

    /** What to multiply brightness by, on the shader's brightening curve. */
    val factor: Float get() = exp(correction)

    fun reset() {
        correction = 0f
    }

    fun update(brighter: Float) {
        correction = ((correction - brighter) * RELEASE).coerceIn(-0.7f, 0.9f)
    }

    private companion object {
        const val RELEASE = 0.965f
    }
}
