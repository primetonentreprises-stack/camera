package com.fieldlight.aihdrvideo

/**
 * Judges how backlit the scene is and eases the tone strength toward it over
 * about a second and a half, slowly enough that brightness never flickers.
 */
internal class SceneMeter {
    var lift = NORMAL_LIFT; private set
    var hold = NORMAL_HOLD; private set

    /** [luma] holds brightness from 0 to 255. */
    fun update(luma: FloatArray) {
        var dark = 0
        var bright = 0
        for (value in luma) {
            if (value < 75f) dark++ else if (value > 195f) bright++
        }
        val darkShare = dark.toFloat() / luma.size
        val brightShare = bright.toFloat() / luma.size
        val backlit = ((darkShare - 0.12f) / 0.33f).coerceIn(0f, 1f) *
            ((brightShare - 0.04f) / 0.16f).coerceIn(0f, 1f)
        lift += EASE * (NORMAL_LIFT + backlit * 0.45f - lift)
        hold += EASE * (NORMAL_HOLD + backlit * 0.03f - hold)
    }

    private companion object {
        const val NORMAL_LIFT = 0.42f
        const val NORMAL_HOLD = 0.035f
        const val EASE = 0.022f
    }
}

/** What the engine does for each frame, from lightest to heaviest. */
internal enum class ProcessingLevel(val label: String, val stabilize: Boolean, val denoise: Boolean) {
    TONE("tone", false, false),
    STEADY("tone + stabilise", true, false),
    FULL("tone + stabilise + denoise", true, true)
}

/**
 * Watches whether the phone keeps up and drops the heaviest step when it does
 * not. It never climbs back during a session, so the picture does not pulse
 * between levels.
 */
internal class LoadGovernor(private val holdFull: Boolean) {
    @Volatile var level = ProcessingLevel.FULL; private set
    @Volatile var framesPerSecond = 0; private set
    @Volatile var droppedPercent = 0; private set
    @Volatile var busyMillis = 0; private set

    private var windowStart = 0L
    private var drawn = 0
    private var dropped = 0
    private var busyNanos = 0L
    private var windows = 0
    private var strikes = 0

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
        windows++
        // The first two seconds include start-up work and are not representative.
        if (windows > 2) {
            if (droppedPercent >= 8 || busyMillis >= 30) strikes++ else strikes = 0
            if (strikes >= 2 && level.ordinal > 0 && !holdFull) {
                level = ProcessingLevel.entries[level.ordinal - 1]
                strikes = 0
                windows = 1
            }
        }
        windowStart = endNanos
        drawn = 0
        dropped = 0
        busyNanos = 0L
    }
}
