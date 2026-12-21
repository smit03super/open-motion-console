package dev.openmotion.console

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** What this camera's sensor can be told to do. */
data class SensorLimits(val minExposureNanos: Long, val maxExposureNanos: Long, val minIso: Int, val maxIso: Int)

/**
 * Freezes fast hands. Indoors, automatic exposure holds each frame open for most of its 33 ms, which
 * smears a swinging hand until the pose model loses it. This learns the brightness automatic exposure
 * settles on, then switches to a short exposure with proportionally more gain and keeps the picture at
 * that brightness itself. Too little light, a big lighting change, or a camera that ignores the request
 * all lead back to automatic.
 *
 * Exposures are whole flicker periods of mains lighting, so lamps do not cause bands. Thread-safe:
 * results come from the camera's thread, frames from the analysis thread.
 */
class MotionExposure(private val limits: SensorLimits) {
    sealed interface Command {
        data object Auto : Command
        data class Manual(val exposureNanos: Long, val iso: Int) : Command
    }

    private var manual: Command.Manual? = null
    private var since = 0L
    private var lastStep = 0L
    private var outOfRangeSince = 0L
    private var strikes = 0

    // Latest capture result.
    private var exposure = 0L
    private var gain = 0f
    private var settled = false
    private var mains50 = false

    private var luma = -1f
    private var wantedLuma = 0f

    /** Camera metadata for a frame. [gain] is total sensitivity in ISO terms. */
    @Synchronized
    fun onResult(exposureNanos: Long, gain: Float, settled: Boolean, mains50: Boolean) {
        exposure = exposureNanos
        this.gain = gain
        this.settled = settled
        this.mains50 = mains50
    }

    /** Call per frame with its mean brightness (0..255). Returns a change to make, or null. */
    @Synchronized
    fun onFrame(meanLuma: Float, now: Long): Command? {
        if (since == 0L) since = now
        luma = if (luma < 0f) meanLuma else luma + (meanLuma - luma) * LUMA_SMOOTH
        val m = manual
        return if (m == null) considerManual(now) else hold(m, now)
    }

    private fun considerManual(now: Long): Command? {
        val wait = if (strikes == 0) SETTLE_NANOS else RETRY_NANOS
        if (strikes >= MAX_STRIKES || now - since < wait || !settled || luma < MIN_LUMA) return null
        val period = if (mains50) FLICKER_50 else FLICKER_60
        val light = exposure.toDouble() * gain
        for (periods in 1..2) {
            val target = period * periods
            if (target !in limits.minExposureNanos..limits.maxExposureNanos) continue
            // Bright enough already: automatic is as short as we would go.
            if (exposure <= target * 1.2) return null
            val iso = light / target
            if (limits.maxIso < iso * MIN_BRIGHTNESS) continue
            wantedLuma = luma
            lastStep = now
            return apply(Command.Manual(target, iso.toInt().coerceIn(limits.minIso, limits.maxIso)), now)
        }
        return null
    }

    private fun hold(m: Command.Manual, now: Long): Command? {
        if (now - since < TAKE_EFFECT_NANOS) return null
        if (exposure > m.exposureNanos * 1.5) {
            strikes++
            return automatic(now)
        }
        val ratio = wantedLuma / max(luma, 1f)
        val stuck = (ratio > GIVE_UP_DARK && m.iso >= limits.maxIso) || (ratio < GIVE_UP_BRIGHT && m.iso <= limits.minIso)
        if (!stuck) outOfRangeSince = 0L
        else if (outOfRangeSince == 0L) outOfRangeSince = now
        else if (now - outOfRangeSince > GIVE_UP_NANOS) {
            strikes = max(strikes, 1)
            return automatic(now)
        }
        if (now - lastStep < STEP_NANOS || abs(ratio - 1f) < DEADBAND) return null
        lastStep = now
        val iso = (m.iso * min(max(ratio, 1f / MAX_STEP), MAX_STEP)).toInt().coerceIn(limits.minIso, limits.maxIso)
        if (iso == m.iso) return null
        return m.copy(iso = iso).also { manual = it }
    }

    private fun apply(command: Command.Manual, now: Long): Command {
        manual = command
        since = now
        outOfRangeSince = 0L
        return command
    }

    private fun automatic(now: Long): Command {
        manual = null
        since = now
        settled = false
        outOfRangeSince = 0L
        return Command.Auto
    }

    private companion object {
        const val FLICKER_60 = 8_333_333L
        const val FLICKER_50 = 10_000_000L
        const val LUMA_SMOOTH = 0.1f
        /** A covered lens or a camera still starting up teaches nothing. */
        const val MIN_LUMA = 12f
        /** A picture somewhat darker than automatic is worth it for sharp hands; darker than this is not. */
        const val MIN_BRIGHTNESS = 0.6
        const val SETTLE_NANOS = 1_500_000_000L
        const val RETRY_NANOS = 10_000_000_000L
        const val TAKE_EFFECT_NANOS = 700_000_000L
        const val STEP_NANOS = 400_000_000L
        const val DEADBAND = 0.15f
        const val MAX_STEP = 1.4f
        const val GIVE_UP_DARK = 2.2f
        const val GIVE_UP_BRIGHT = 0.6f
        const val GIVE_UP_NANOS = 2_000_000_000L
        const val MAX_STRIKES = 3
    }
}
