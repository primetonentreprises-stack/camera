package com.fieldlight.aihdrvideo

import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class GlException(message: String) : RuntimeException(message)

internal fun checkGl(where: String) {
    val error = GLES20.glGetError()
    if (error != GLES20.GL_NO_ERROR) throw GlException("$where: GL error 0x${error.toString(16)}")
}

/** One graphics context, able to draw into camera and encoder surfaces. */
internal class EglCore {
    private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: EGLContext
    private val idle: EGLSurface

    init {
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) fail("eglInitialize")
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val found = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        if (!EGL14.eglChooseConfig(display, wanted, 0, found, 0, 1, count, 0) || count[0] == 0) {
            fail("eglChooseConfig")
        }
        config = found[0]!!
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        if (context == EGL14.EGL_NO_CONTEXT) fail("eglCreateContext")
        idle = EGL14.eglCreatePbufferSurface(
            display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        use(idle)
    }

    fun useIdle() = use(idle)

    fun use(surface: EGLSurface) {
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) fail("eglMakeCurrent")
    }

    fun createWindow(surface: Surface): EGLSurface {
        val window = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (window == null || window == EGL14.EGL_NO_SURFACE) fail("eglCreateWindowSurface")
        return window!!
    }

    /** Returns false when the receiver has gone away. */
    fun show(surface: EGLSurface, timestampNanos: Long): Boolean {
        EGLExt.eglPresentationTimeANDROID(display, surface, timestampNanos)
        return EGL14.eglSwapBuffers(display, surface)
    }

    fun destroyWindow(surface: EGLSurface) {
        EGL14.eglDestroySurface(display, surface)
    }

    fun release() {
        EGL14.eglMakeCurrent(
            display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
        )
        EGL14.eglDestroySurface(display, idle)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }

    private fun fail(step: String): Nothing =
        throw GlException("$step failed: 0x${EGL14.eglGetError().toString(16)}")
}

/** An off-screen picture that can be drawn into and then read. */
internal class Canvas(val width: Int, val height: Int, filtered: Boolean) {
    val texture: Int
    val buffer: Int

    init {
        val id = IntArray(1)
        GLES20.glGenTextures(1, id, 0)
        texture = id[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        val filter = if (filtered) GLES20.GL_LINEAR else GLES20.GL_NEAREST
        setTextureOptions(GLES20.GL_TEXTURE_2D, filter)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glGenFramebuffers(1, id, 0)
        buffer = id[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, buffer)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texture, 0
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) throw GlException("canvas ${width}x$height: $status")
    }

    fun release() {
        GLES20.glDeleteFramebuffers(1, intArrayOf(buffer), 0)
        GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
    }
}

internal fun setTextureOptions(target: Int, filter: Int) {
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, filter)
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, filter)
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
}

internal fun createCameraTexture(): Int {
    val id = IntArray(1)
    GLES20.glGenTextures(1, id, 0)
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id[0])
    setTextureOptions(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_LINEAR)
    return id[0]
}

/** A shader read from assets. [fromCamera] reads the camera's own texture type. */
internal class Shader(context: Context, name: String, private val fromCamera: Boolean) {
    private val program: Int
    private val locations = HashMap<String, Int>()
    private var units = 0

    init {
        val header = "#version 100\n" +
            (if (fromCamera) "#extension GL_OES_EGL_image_external : require\n" else "") +
            "#define FRAME_SAMPLER ${if (fromCamera) "samplerExternalOES" else "sampler2D"}\n"
        val vertex = compile(GLES20.GL_VERTEX_SHADER, "#version 100\n" + read(context, "video_vertex"))
        val fragment = compile(GLES20.GL_FRAGMENT_SHADER, header + read(context, name))
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glBindAttribLocation(program, 0, "aPosition")
        GLES20.glLinkProgram(program)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw GlException("$name: ${GLES20.glGetProgramInfoLog(program)}")
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
    }

    private fun read(context: Context, name: String): String =
        context.assets.open("shaders/$name.glsl").bufferedReader().use { it.readText() }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) throw GlException("shader: ${GLES20.glGetShaderInfoLog(shader)}")
        return shader
    }

    private fun at(name: String): Int =
        locations.getOrPut(name) { GLES20.glGetUniformLocation(program, name) }

    fun begin(warp: FloatArray, historyWarp: FloatArray, frameMatrix: FloatArray) {
        GLES20.glUseProgram(program)
        units = 0
        GLES20.glUniformMatrix3fv(at("uWarp"), 1, false, warp, 0)
        GLES20.glUniformMatrix3fv(at("uHistoryWarp"), 1, false, historyWarp, 0)
        GLES20.glUniformMatrix4fv(at("uFrameMatrix"), 1, false, frameMatrix, 0)
    }

    /** The picture being processed: straight from the camera, or already denoised. */
    fun frame(texture: Int) = bind(
        "uFrame", texture, if (fromCamera) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D
    )

    fun picture(name: String, texture: Int) = bind(name, texture, GLES20.GL_TEXTURE_2D)

    private fun bind(name: String, texture: Int, target: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + units)
        GLES20.glBindTexture(target, texture)
        GLES20.glUniform1i(at(name), units++)
    }

    fun value(name: String, x: Float) = GLES20.glUniform1f(at(name), x)
    fun value(name: String, x: Float, y: Float) = GLES20.glUniform2f(at(name), x, y)

    fun draw(buffer: Int, width: Int, height: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, buffer)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, FULL_SCREEN)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    fun release() = GLES20.glDeleteProgram(program)

    private companion object {
        val FULL_SCREEN = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    }
}
