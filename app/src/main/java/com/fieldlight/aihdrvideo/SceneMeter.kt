package com.fieldlight.aihdrvideo

import kotlin.math.log2
import kotlin.math.max

/** How the camera is exposing right now, reported with every frame it takes. */
internal class LightReading {
    @Volatile var iso = 0; private set
    @Volatile var millis = 0f; private set

    fun update(sensitivity: Int?, boost: Int?, exposureNanos: Long?) {
        if (sensitivity == null || exposureNanos == null) return
        iso = sensitivity * (boost ?: 100) / 100
        millis = exposureNanos / 1_000_000f
    }

    /** 0 in daylight, rising to 1 in a dim room; null when the camera does not say. */
    fun dimness(): Float? {
        val effort = iso * millis
        if (effort <= 0f) return null
        return (log2(effort / 3000f) / 3f).coerceIn(0f, 1f)
    }
}

/**
 * Judges how dim and how backlit the scene is and eases the settings toward it
 * over about a second and a half, slowly enough that brightness never flickers.
 */
internal class SceneMeter(private val light: LightReading) {
    var lift = NORMAL_LIFT; private set
    var hold = NORMAL_HOLD; private set
    var gain = 1f; private set
    var dim = 0f; private set
    var backlight = 0f; private set
    private var started = false

    /** [luma] holds brightness from 0 to 255; [clean] says noise removal is running. */
    fun update(luma: FloatArray, clean: Boolean) {
        var dark = 0
        var bright = 0
        var sum = 0f
        for (value in luma) {
            sum += value
            if (value < 75f) dark++ else if (value > 195f) bright++
        }
        val mean = (sum / luma.size / 255f).coerceIn(0.02f, 0.98f)
        val darkShare = dark.toFloat() / luma.size
        val brightShare = bright.toFloat() / luma.size

        val dimNow = light.dimness() ?: ((0.36f - mean) / 0.12f).coerceIn(0f, 1f)
        val needed = TARGET_MEAN * (1f - mean) / (mean * (1f - TARGET_MEAN))
        // Without noise removal, strong brightening would mostly show grain.
        val limit = if (clean) 3f else 2.2f
        val gainNow = 1f + (needed.coerceIn(1f, limit) - 1f) * dimNow
        val backlit = (1f - dimNow) * ((darkShare - 0.12f) / 0.33f).coerceIn(0f, 1f) *
            ((brightShare - 0.04f) / 0.16f).coerceIn(0f, 1f)

        val ease = if (started) EASE else 1f
        started = true
        dim += ease * (dimNow - dim)
        gain += ease * (gainNow - gain)
        backlight += ease * (backlit - backlight)
        // The dim-scene brightening already raises shadows, so add less on top.
        lift += ease * (NORMAL_LIFT * (1f - 0.7f * dimNow) + backlit * 0.45f - lift)
        hold += ease * (NORMAL_HOLD + backlit * 0.03f - hold)
    }

    private companion object {
        const val NORMAL_LIFT = 0.42f
        const val NORMAL_HOLD = 0.035f
        const val TARGET_MEAN = 0.52f
        const val EASE = 0.03f
    }
}

/** What the engine does for each frame, from lightest to heaviest. */
internal enum class ProcessingLevel(val label: String, val stabilize: Boolean, val denoise: Boolean) {
    TONE("tone", false, false),
    STEADY("tone + stabilise", true, false),
    FULL("tone + stabilise + denoise", true, true)
}

/**
 * Watches whether the phone keeps up. Drops the heaviest step when it does not,
 * and tries it again once there is clear room, waiting longer after each failure.
 * It never steps up while recording, so a clip does not change halfway.
 */
internal class LoadGovernor(private val holdFull: Boolean) {
    @Volatile var level = ProcessingLevel.FULL; private set
    @Volatile var framesPerSecond = 0; private set
    @Volatile var droppedPercent = 0; private set
    @Volatile var busyMillis = 0; private set
    @Volatile var recording = false
    /** Why the last step down happened, for the info panel. */
    @Volatile var lastDrop = ""; private set

    private var tooHeavy = false

    /** True once when even the lightest processing is too much at this video size. */
    fun takeTooHeavy(): Boolean = tooHeavy.also { tooHeavy = false }

    private var windowStart = 0L
    private var drawn = 0
    private var dropped = 0
    private var busyNanos = 0L
    private var settling = WARM_UP
    private var strikes = 0
    private var calm = 0
    private var patience = FIRST_WAIT

    fun frameDone(startNanos: Long, endNanos: Long, missed: Int) {
        if (windowStart == 0L) windowStart = startNanos
        drawn++
        dropped += missed
        busyNanos += endNanos - startNanos
        val elapsed = endNanos - windowStart
        if (elapsed < 1_000_000_000L) return

        framesPerSecond = Math.round(drawn * 1e9f / elapsed)
        droppedPercent = 100 * dropped / (drawn + dropped)
        busyMillis = (busyNanos / drawn / 1_000_000L).toInt()
        windowStart = endNanos
        drawn = 0
        dropped = 0
        busyNanos = 0L
        // The first seconds include start-up work and say little about the phone.
        if (settling > 0) settling-- else judge()
    }

    private fun judge() {
        val struggling = droppedPercent >= 10 || busyMillis >= 31
        strikes = if (struggling) strikes + 1 else max(0, strikes - 1)
        calm = if (busyMillis <= 22 && droppedPercent <= 2) calm + 1 else 0
        if (strikes >= 3 && level.ordinal > 0 && !holdFull) {
            lastDrop = "${level.label}: $busyMillis ms, $droppedPercent% dropped"
            change(level.ordinal - 1)
            patience = (patience * 2).coerceAtMost(LONGEST_WAIT)
        } else if (strikes >= 4 && level.ordinal == 0 && !holdFull) {
            strikes = 0
            tooHeavy = true
        } else if (calm >= patience && level != ProcessingLevel.FULL && !recording) {
            change(level.ordinal + 1)
        }
    }

    private fun change(to: Int) {
        level = ProcessingLevel.entries[to]
        strikes = 0
        calm = 0
        settling = 2
    }

    private companion object {
        const val WARM_UP = 6
        const val FIRST_WAIT = 4
        const val LONGEST_WAIT = 120
    }
}
