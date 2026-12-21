package dev.openmotion.console

/**
 * Chooses the overlay's drawing height. Never more than 1080 lines (the display hardware scales up for
 * free), and 720 once games keep missing display refreshes, which gives the GPU less than half the
 * pixels to fill while it also runs pose tracking. Stays there: going back would hitch again.
 */
class RenderScale {
    var maxHeight = FULL
        private set
    private var slowSeconds = 0

    /** Report once per second of play; true when [maxHeight] changed. */
    fun report(fps: Float, refreshRate: Float): Boolean {
        slowSeconds = if (fps < minOf(refreshRate, 60f) * SLOW) slowSeconds + 1 else 0
        if (maxHeight == REDUCED || slowSeconds < PATIENCE) return false
        maxHeight = REDUCED
        return true
    }

    private companion object {
        const val FULL = 1080
        const val REDUCED = 720
        const val SLOW = 0.85f
        const val PATIENCE = 4
    }
}
