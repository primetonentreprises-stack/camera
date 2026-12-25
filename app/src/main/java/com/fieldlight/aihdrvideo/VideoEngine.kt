package com.fieldlight.aihdrvideo

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.sin

/** Plugs [VideoEngine] into CameraX for both the screen and the recording. */
internal class VideoEngineEffect(val engine: VideoEngine) : CameraEffect(
    PREVIEW or VIDEO_CAPTURE, engine.executor, engine, { engine.fail(it) }
)

/**
 * Receives camera frames, runs them through [FramePipeline] on its own graphics
 * thread and hands them on. Late frames are skipped rather than queued, so the
 * picture never falls behind.
 */
internal class VideoEngine(
    private val context: Context,
    holdFull: Boolean,
    private val light: LightReading,
    private val phoneSharpens: Boolean,
    private val onSize: (Size) -> Unit,
    private val onTooHeavy: () -> Unit,
    private val onFailure: (Throwable) -> Unit
) : SurfaceProcessor {

    private val drawingThread = HandlerThread("VideoEngine", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(drawingThread.looper)
    val executor = Executor { handler.post(it) }

    // Arrivals are counted on their own thread, so frames missed while drawing are noticed.
    private val arrivalThread = HandlerThread("FrameArrivals").apply { start() }
    private val arrivals = Handler(arrivalThread.looper)

    /** Off shows the camera's own picture. Can be changed at any time. */
    @Volatile var enabled = true
    val load = LoadGovernor(holdFull)
    @Volatile var pictureReport = ""; private set
    @Volatile var exposure: ExposureStabilityController? = null

    init {
        // Android compiles code only once it has seen it run. Practising the movement
        // maths in the background keeps the first real frames from being slow.
        thread(name = "MotionWarmUp", priority = Thread.MIN_PRIORITY) {
            val practice = MotionEstimator(90, 160)
            val picture = FloatArray(90 * 160)
            repeat(60) { round ->
                for (i in picture.indices) picture[i] = 128f + 90f * sin(i * 0.31f + (i / 90) * 0.2f + round * 0.1f)
                practice.estimate(picture)
            }
        }
    }

    private class Output(val source: SurfaceOutput, val window: EGLSurface) {
        var pipeline: FramePipeline? = null
        val matrix = FloatArray(16)
    }

    private class Input(val texture: Int, val stream: SurfaceTexture, val surface: Surface)

    private var egl: EglCore? = null
    private val outputs = ArrayList<Output>()
    private var input: Input? = null
    private var openInputs = 0
    private var releasing = false
    private val failed = AtomicBoolean(false)
    private val waiting = AtomicInteger(0)
    private val streamMatrix = FloatArray(16)

    fun fail(error: Throwable) {
        Log.e(TAG, "Video engine stopped", error)
        if (failed.compareAndSet(false, true)) onFailure(error)
    }

    private inline fun guarded(work: () -> Unit) {
        try {
            work()
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun graphics(): EglCore = egl ?: EglCore().also { egl = it }

    override fun onInputSurface(request: SurfaceRequest) {
        if (releasing || failed.get()) {
            request.willNotProvideSurface()
            return
        }
        try {
            graphics().useIdle()
            val texture = createCameraTexture()
            val stream = SurfaceTexture(texture)
            stream.setDefaultBufferSize(request.resolution.width, request.resolution.height)
            val next = Input(texture, stream, Surface(stream))
            input = next
            openInputs++
            waiting.set(0)
            stream.setOnFrameAvailableListener({
                // Only one drawing job is ever queued, whatever the camera does.
                if (waiting.getAndIncrement() == 0) handler.post { drawNewest() }
            }, arrivals)
            request.provideSurface(next.surface, executor) { closeInput(next) }
        } catch (e: Exception) {
            request.willNotProvideSurface()
            fail(e)
        }
    }

    private fun closeInput(closing: Input) {
        closing.stream.setOnFrameAvailableListener(null)
        closing.surface.release()
        closing.stream.release()
        if (egl != null) GLES20.glDeleteTextures(1, intArrayOf(closing.texture), 0)
        if (input === closing) input = null
        openInputs--
        finishReleaseIfIdle()
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (releasing || failed.get()) {
            surfaceOutput.close()
            return
        }
        guarded {
            var opened: Output? = null
            val surface = surfaceOutput.getSurface(executor) {
                opened?.let(::closeOutput)
                surfaceOutput.close()
            }
            opened = Output(surfaceOutput, graphics().createWindow(surface)).also { outputs += it }
            onSize(surfaceOutput.size)
        }
    }

    private fun closeOutput(output: Output) {
        if (!outputs.remove(output)) return
        val core = egl ?: return
        core.useIdle()
        output.pipeline?.release()
        core.destroyWindow(output.window)
        finishReleaseIfIdle()
    }

    private fun drawNewest() {
        val arrived = waiting.getAndSet(0)
        val source = input ?: return
        val core = egl ?: return
        if (releasing || failed.get()) return
        guarded {
            val start = System.nanoTime()
            core.useIdle()
            // Each call moves on by one frame, so catch up to the newest; otherwise a
            // backlog would stay queued as permanent delay.
            repeat(arrived.coerceIn(1, 8)) { source.stream.updateTexImage() }
            source.stream.getTransformMatrix(streamMatrix)
            val timestamp = source.stream.timestamp
            val level = load.level
            val on = enabled
            for (output in outputs.toList()) {
                val size = output.source.size
                core.use(output.window)
                val pipeline = output.pipeline
                    ?: FramePipeline(context, size.width, size.height, light, phoneSharpens).also { output.pipeline = it }
                output.source.updateTransformMatrix(output.matrix, streamMatrix)
                pipeline.prepare(source.texture, output.matrix, timestamp, level, on, exposure)
                pipeline.draw(source.texture, output.matrix, on)
                pictureReport = pipeline.describe()
                if (!core.show(output.window, timestamp)) {
                    Log.w(TAG, "Output went away")
                    closeOutput(output)
                }
            }
            if (outputs.isNotEmpty() && on) {
                load.frameDone(start, System.nanoTime(), maxOf(0, arrived - 1))
                if (load.takeTooHeavy()) onTooHeavy()
            }
        }
    }

    /** Safe to call from any thread, once the camera has been told to stop. */
    fun release() {
        handler.post {
            if (releasing) return@post
            releasing = true
            finishReleaseIfIdle()
            // The camera normally returns its surface at once; do not wait forever.
            handler.postDelayed({ tearDown() }, 4000)
        }
    }

    private fun finishReleaseIfIdle() {
        if (releasing && openInputs == 0 && outputs.isEmpty()) tearDown()
    }

    private fun tearDown() {
        val core = egl
        egl = null
        if (core == null) {
            stopThreads()
            return
        }
        core.useIdle()
        for (output in outputs) {
            output.pipeline?.release()
            core.destroyWindow(output.window)
            output.source.close()
        }
        outputs.clear()
        core.release()
        stopThreads()
    }

    private fun stopThreads() {
        arrivalThread.quitSafely()
        handler.removeCallbacksAndMessages(null)
        drawingThread.quitSafely()
    }

    private companion object {
        const val TAG = "VideoEngine"
    }
}
