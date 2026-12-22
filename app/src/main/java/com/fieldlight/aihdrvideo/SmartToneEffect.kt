@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.fieldlight.aihdrvideo

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Brightens and darkens areas of the frame separately, on the GPU, for preview
 * and recording alike. Every frame is treated by the same fixed rules, so the
 * look itself cannot cause flicker. It cannot recover detail the camera clipped.
 */
internal class SmartToneEffect : GlEffect {
    /** Can be changed at any time; takes effect on the next frame. */
    @Volatile
    var enabled = true

    /** Frames drawn in the last full second, or 0 before the first second is up. */
    @Volatile
    var framesPerSecond = 0
        private set

    private var countedFrames = 0
    private var countStartNanos = 0L

    /** Called on the graphics thread for every frame. */
    private fun countFrame() {
        val now = System.nanoTime()
        if (countStartNanos == 0L) countStartNanos = now
        countedFrames++
        val elapsed = now - countStartNanos
        if (elapsed >= 1_000_000_000L) {
            framesPerSecond = (countedFrames * 1e9 / elapsed).roundToInt()
            countedFrames = 0
            countStartNanos = now
        }
    }

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        SmartToneShaderProgram(context, useHdr) {
            countFrame()
            if (enabled) 1f else 0f
        }
}

private class SmartToneShaderProgram(
    context: Context,
    useHdr: Boolean,
    private val strength: () -> Float
) : BaseGlShaderProgram(useHdr, 1) {

    private val downsample: GlProgram
    private val smooth: GlProgram
    private val applyTone: GlProgram

    private val mapTextures = IntArray(3)
    private val mapBuffers = IntArray(3)
    private var mapWidth = 0
    private var mapHeight = 0
    private var frameWidth = 0
    private var frameHeight = 0

    init {
        try {
            downsample = load(context, "downsample")
            smooth = load(context, "smooth")
            applyTone = load(context, "apply")
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e)
        }
    }

    private fun load(context: Context, name: String): GlProgram =
        GlProgram(
            context,
            "shaders/smart_tone_vertex.glsl",
            "shaders/smart_tone_$name.glsl"
        ).apply {
            setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
            )
        }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        frameWidth = inputWidth
        frameHeight = inputHeight
        val scale = MAP_LONG_SIDE / max(inputWidth, inputHeight).toFloat()
        mapWidth = max(1, (inputWidth * scale).roundToInt())
        mapHeight = max(1, (inputHeight * scale).roundToInt())
        try {
            createMaps()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            // The caller has already selected the output; remember it for the last step.
            val output = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, output, 0)

            val texel = floatArrayOf(1f / mapWidth, 1f / mapHeight)

            downsample.use()
            downsample.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            downsample.setFloatsUniform("uCell", texel)
            draw(downsample, mapBuffers[0], mapWidth, mapHeight)

            smooth.use()
            smooth.setFloatsUniform("uTexel", texel)
            smooth.setSamplerTexIdUniform("uTexSampler", mapTextures[0], 0)
            smooth.setFloatUniform("uSolve", 1f)
            draw(smooth, mapBuffers[1], mapWidth, mapHeight, mapUnit = 0)
            smooth.setSamplerTexIdUniform("uTexSampler", mapTextures[1], 0)
            smooth.setFloatUniform("uSolve", 0f)
            draw(smooth, mapBuffers[2], mapWidth, mapHeight, mapUnit = 0)

            applyTone.use()
            applyTone.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            applyTone.setSamplerTexIdUniform("uMapSampler", mapTextures[2], 1)
            applyTone.setFloatsUniform("uMapSize", floatArrayOf(mapWidth.toFloat(), mapHeight.toFloat()))
            applyTone.setFloatUniform("uStrength", strength())
            draw(applyTone, output[0], frameWidth, frameHeight, mapUnit = 1)
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    private fun draw(program: GlProgram, buffer: Int, width: Int, height: Int, mapUnit: Int = -1) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, buffer)
        GLES20.glViewport(0, 0, width, height)
        program.bindAttributesAndUniforms()
        if (mapUnit >= 0) {
            // Map values are packed across channels and must never be blended by hardware.
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + mapUnit)
            useNearestFiltering()
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GlUtil.checkGlError()
    }

    private fun useNearestFiltering() {
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
    }

    private fun createMaps() {
        deleteMaps()
        GLES20.glGenTextures(3, mapTextures, 0)
        GLES20.glGenFramebuffers(3, mapBuffers, 0)
        val previous = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, previous, 0)
        for (i in 0 until 3) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mapTextures[i])
            useNearestFiltering()
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, mapWidth, mapHeight, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mapBuffers[i])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, mapTextures[i], 0
            )
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, previous[0])
        GlUtil.checkGlError()
    }

    private fun deleteMaps() {
        if (mapTextures[0] == 0) return
        GLES20.glDeleteFramebuffers(3, mapBuffers, 0)
        GLES20.glDeleteTextures(3, mapTextures, 0)
        mapTextures.fill(0)
        mapBuffers.fill(0)
    }

    override fun release() {
        super.release()
        try {
            deleteMaps()
            downsample.delete()
            smooth.delete()
            applyTone.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    private companion object {
        const val MAP_LONG_SIDE = 128f
    }
}
