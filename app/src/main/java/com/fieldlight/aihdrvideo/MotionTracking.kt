package com.fieldlight.aihdrvideo

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Movement from this frame to the previous one, in small-map pixels about the centre. */
internal class Motion(
    val x: Float,
    val y: Float,
    val rotation: Float,
    val scale: Float,
    val reliable: Boolean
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
        var spread = 60.0
        repeat(7) {
            if (!refine(currentHalf, previousHalf, halfWidth, halfHeight, 1, spread)) return Motion.NONE
            spread = max(12.0, residual * 3.5)
        }
        warp[0] *= 2.0
        warp[1] *= 2.0
        repeat(4) {
            if (!refine(current, previous, width, height, 2, spread)) return Motion.NONE
            spread = max(10.0, residual * 3.0)
        }
        val plausible = abs(warp[0]) < width * 0.2 && abs(warp[1]) < height * 0.2 &&
            abs(warp[2]) < 0.12 && abs(warp[3]) < 0.12 && agreeingShare > 0.5
        if (!plausible) return Motion.NONE
        return Motion(warp[0].toFloat(), warp[1].toFloat(), warp[2].toFloat(), warp[3].toFloat(), true)
    }

    private fun refine(
        now: FloatArray, before: FloatArray, w: Int, h: Int, stride: Int, spread: Double
    ): Boolean {
        normal.fill(0.0)
        val centerX = (w - 1) / 2.0
        val centerY = (h - 1) / 2.0
        val a = 1.0 + warp[3]
        val b = warp[2]
        var absolute = 0.0
        var agreeing = 0
        var count = 0
        var y = 1
        while (y < h - 1) {
            val py = y - centerY
            var x = 1
            while (x < w - 1) {
                val px = x - centerX
                val sx = a * px - b * py + warp[0] + centerX
                val sy = b * px + a * py + warp[1] + centerY
                val ix = sx.toInt()
                val iy = sy.toInt()
                if (sx >= 0.0 && sy >= 0.0 && ix < w - 1 && iy < h - 1) {
                    val i = y * w + x
                    val gx = 0.5 * (now[i + 1] - now[i - 1])
                    val gy = 0.5 * (now[i + w] - now[i - w])
                    val fx = sx - ix
                    val fy = sy - iy
                    val j = iy * w + ix
                    val top = before[j] + fx * (before[j + 1] - before[j])
                    val bottom = before[j + w] + fx * (before[j + w + 1] - before[j + w])
                    val error = now[i] - (top + fy * (bottom - top))
                    val ratio = error / spread
                    val inlier = 1.0 - ratio * ratio
                    val weight = if (inlier > 0.0) inlier * inlier else 0.0
                    val j2 = -py * gx + px * gy
                    val j3 = px * gx + py * gy
                    accumulate(gx, gy, j2, j3, error, weight)
                    absolute += min(abs(error), 60.0)
                    if (abs(error) < 14.0) agreeing++
                    count++
                }
                x += stride
            }
            y += stride
        }
        if (count < w * h / (4 * stride * stride)) return false
        residual = absolute / count
        agreeingShare = agreeing.toDouble() / count
        // Too little texture (a blank wall, darkness) to say anything.
        if (normal[0] < count * 0.15 || normal[7] < count * 0.15) return false
        if (!solve()) return false
        for (k in 0 until 4) warp[k] += step[k]
        return true
    }

    private fun accumulate(j0: Double, j1: Double, j2: Double, j3: Double, error: Double, w: Double) {
        if (w == 0.0) return
        val n = normal
        n[0] += w * j0 * j0; n[1] += w * j0 * j1; n[2] += w * j0 * j2; n[3] += w * j0 * j3
        n[4] += w * j0; n[5] += w * j0 * error
        n[7] += w * j1 * j1; n[8] += w * j1 * j2; n[9] += w * j1 * j3
        n[10] += w * j1; n[11] += w * j1 * error
        n[14] += w * j2 * j2; n[15] += w * j2 * j3; n[16] += w * j2; n[17] += w * j2 * error
        n[21] += w * j3 * j3; n[22] += w * j3; n[23] += w * j3 * error
        n[28] += w; n[29] += w * error
    }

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
