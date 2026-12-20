package dev.openmotion.console

/** Events per second over a sliding one-second window. Thread-safe. */
class RateCounter(private val windowNanos: Long = 1_000_000_000L) {
    private val times = ArrayDeque<Long>()

    @Synchronized
    fun tick(now: Long = System.nanoTime()) {
        times.addLast(now)
        trim(now)
    }

    @Synchronized
    fun rate(now: Long = System.nanoTime()): Float {
        trim(now)
        return times.size * 1e9f / windowNanos
    }

    private fun trim(now: Long) {
        while (times.isNotEmpty() && now - times.first() > windowNanos) times.removeFirst()
    }
}
