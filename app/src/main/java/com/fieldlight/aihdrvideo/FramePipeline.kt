package com.fieldlight.aihdrvideo

import android.content.Context
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * All the processing for one output size. Runs on the graphics thread:
 * measure brightness, track movement, average out noise, then draw the
 * stabilised and tone-adjusted picture.
 */
internal class FramePipeline(
    context: Context,
    private val width: Int,
    private val height: Int,
    light: LightReading,
    private val phoneSharpens: Boolean
) {
    private val mapScale = MAP_LONG_SIDE / max(width, height)
    private val mapWidth = even(width * mapScale)
    private val mapHeight = even(height * mapScale)

    private val measure = Shader(context, "video_measure", true)
    private val surroundings = Shader(context, "video_surroundings", false)
    private val denoise = Shader(context, "video_denoise", true)
    private val finishFromCamera = Shader(context, "video_finish", true)
    private val finishFromHistory = Shader(context, "video_finish", false)

    private val map = Canvas(mapWidth, mapHeight, false)
    private val weights = Canvas(mapWidth / 2, mapHeight / 2, false)
    private val smoothWeights = Canvas(mapWidth / 2, mapHeight / 2, true)
    private var history: Array<Canvas>? = null
    private var latest = 0
    private var historyUsable = false

    private val pixels = ByteBuffer.allocateDirect(mapWidth * mapHeight * 4).order(ByteOrder.nativeOrder())
    private val bytes = ByteArray(mapWidth * mapHeight * 4)
    private val luma = FloatArray(mapWidth * mapHeight)
    private val estimator = MotionEstimator(mapWidth, mapHeight)
    private val stabilizer = Stabilizer(mapWidth.toFloat(), mapHeight.toFloat())
    private val meter = SceneMeter(light)
    private val evener = ExposureSmoother()
    private var fresh = true
    private var lastTimestamp = 0L

    private val warp = FloatArray(9)
    private val historyWarp = FloatArray(9)
    private var tracking = false

    /** Works out everything about this frame; [draw] then shows it. */
    fun prepare(
        cameraTexture: Int,
        matrix: FloatArray,
        timestamp: Long,
        level: ProcessingLevel,
        enabled: Boolean,
        exposure: ExposureStabilityController?
    ) {
        val gap = timestamp - lastTimestamp
        lastTimestamp = timestamp
        if (gap !in 1L..250_000_000L) {
            fresh = true
            tracking = false
        }
        val stabilize = enabled && level.stabilize
        val clean = enabled && level.denoise

        measure.begin(IDENTITY_3, IDENTITY_3, matrix)
        measure.frame(cameraTexture)
        measure.value("uCellX", matrix[0] / mapWidth, matrix[1] / mapWidth)
        measure.value("uCellY", matrix[4] / mapHeight, matrix[5] / mapHeight)
        measure.draw(map.buffer, mapWidth, mapHeight)
        readBrightness()
        meter.update(luma, clean)
        exposure?.measure(luma, mapWidth, mapHeight)

        var motion = Motion.NONE
        if (stabilize || clean) {
            if (!tracking) estimator.reset()
            tracking = true
            motion = estimator.estimate(luma)
        } else {
            tracking = false
        }
        if (fresh) {
            stabilizer.reset(stabilize)
            evener.reset()
        }
        evener.update(motion.brighter)
        stabilizer.update(motion, stabilize)

        val stepX = 2f / mapWidth
        val stepY = 2f / mapHeight
        solveSurroundings(map, weights, stepX, stepY, 0.5f / mapWidth, 0.5f / mapHeight, 1f)
        solveSurroundings(weights, smoothWeights, stepX, stepY, 1f / mapWidth, 1f / mapHeight, 0f)

        if (clean) addToHistory(cameraTexture, matrix, motion) else dropHistory()
        fresh = false
    }

    fun draw(cameraTexture: Int, matrix: FloatArray, enabled: Boolean) {
        val canvases = history
        placeWarp(
            warp, 1f / stabilizer.zoom, stabilizer.rotation, stabilizer.shiftX, stabilizer.shiftY
        )
        val finish: Shader
        if (canvases != null) {
            finish = finishFromHistory
            finish.begin(warp, IDENTITY_3, IDENTITY_4)
            finish.frame(canvases[latest].texture)
            finish.value("uPixelDiagonal", 1f / width, 1f / height)
        } else {
            finish = finishFromCamera
            finish.begin(warp, IDENTITY_3, matrix)
            finish.frame(cameraTexture)
            finish.value(
                "uPixelDiagonal",
                matrix[0] / width + matrix[4] / height, matrix[1] / width + matrix[5] / height
            )
        }
        finish.picture("uSurroundings", smoothWeights.texture)
        finish.value("uStrength", if (enabled) 1f else 0f)
        // Outlines only need softening where the phone draws them, and in good light.
        // Otherwise give back the crispness lost to zooming and noise removal.
        val soften = if (phoneSharpens) 0.6f * (1f - meter.dim) else if (canvases != null) -0.5f - 0.3f * meter.dim else -0.2f
        finish.value("uSoften", soften)
        finish.value("uEven", evener.factor)
        finish.value("uBacklit", meter.backlight)
        finish.value("uGain", meter.gain)
        finish.value("uDim", meter.dim)
        finish.value("uLift", meter.lift)
        finish.value("uHold", meter.hold)
        finish.draw(0, width, height)
        checkGl("draw")
    }

    private fun readBrightness() {
        pixels.clear()
        GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 1)
        GLES20.glReadPixels(
            0, 0, mapWidth, mapHeight, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels
        )
        pixels.get(bytes)
        for (i in luma.indices) {
            val high = bytes[4 * i].toInt() and 0xFF
            val low = bytes[4 * i + 1].toInt() and 0xFF
            luma[i] = (high * 256 + low) / 257f
        }
    }

    private fun solveSurroundings(
        from: Canvas, to: Canvas, stepX: Float, stepY: Float, halfX: Float, halfY: Float, solve: Float
    ) {
        surroundings.begin(IDENTITY_3, IDENTITY_3, IDENTITY_4)
        surroundings.picture("uMap", from.texture)
        surroundings.value("uStep", stepX, stepY)
        surroundings.value("uHalfTexel", halfX, halfY)
        surroundings.value("uSolve", solve)
        surroundings.draw(to.buffer, to.width, to.height)
    }

    private fun addToHistory(cameraTexture: Int, matrix: FloatArray, motion: Motion) {
        val canvases = history ?: arrayOf(Canvas(width, height, true), Canvas(width, height, true))
            .also { history = it; historyUsable = false }
        placeWarp(historyWarp, 1f + motion.scale, motion.rotation, motion.x, motion.y)
        val next = 1 - latest
        denoise.begin(IDENTITY_3, historyWarp, matrix)
        denoise.frame(cameraTexture)
        denoise.picture("uHistory", canvases[latest].texture)
        denoise.value("uPixelX", matrix[0] / width, matrix[1] / width)
        denoise.value("uPixelY", matrix[4] / height, matrix[5] / height)
        denoise.value("uKeep", if (historyUsable && !fresh && motion.reliable) HISTORY_SHARE + 0.1f * meter.dim else 0f)
        denoise.value("uDim", meter.dim)
        denoise.draw(canvases[next].buffer, width, height)
        latest = next
        historyUsable = true
    }

    private fun dropHistory() {
        history?.forEach { it.release() }
        history = null
        historyUsable = false
    }

    /** Writes a zoom, turn and shift (in map pixels about the centre) as a texture-space matrix. */
    private fun placeWarp(out: FloatArray, zoom: Float, turn: Float, x: Float, y: Float) {
        val c = zoom * cos(turn)
        val s = zoom * sin(turn)
        val w = mapWidth.toFloat()
        val h = mapHeight.toFloat()
        out[0] = c; out[1] = s * w / h; out[2] = 0f
        out[3] = -s * h / w; out[4] = c; out[5] = 0f
        out[6] = 0.5f + x / w - 0.5f * (out[0] + out[3])
        out[7] = 0.5f + y / h - 0.5f * (out[1] + out[4])
        out[8] = 1f
    }

    /** What the picture settings are doing, for the info panel. */
    fun describe(): String = "Brightening: %.1fx".format(meter.gain)

    fun release() {
        dropHistory()
        map.release(); weights.release(); smoothWeights.release()
        measure.release(); surroundings.release(); denoise.release()
        finishFromCamera.release(); finishFromHistory.release()
    }

    private companion object {
        const val MAP_LONG_SIDE = 160f
        const val HISTORY_SHARE = 0.75f
        val IDENTITY_3 = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val IDENTITY_4 = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
        fun even(value: Float): Int = max(8, 2 * (value / 2f).roundToInt())
    }
}
