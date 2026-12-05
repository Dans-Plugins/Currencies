package com.dansplugins.currencies.persistence

/**
 * Counts writes still running on async threads, so that the plugin can wait for them while it
 * disables instead of closing the connection pool under them.
 */
class WritesInFlight {

    private var count = 0
    private val lock = Object()

    fun begin() {
        synchronized(lock) { count++ }
    }

    fun end() {
        synchronized(lock) {
            if (count > 0) count--
            if (count == 0) lock.notifyAll()
        }
    }

    val isIdle: Boolean
        get() = synchronized(lock) { count == 0 }

    /** Waits up to [timeoutMillis] for every write to end, and returns whether they all did. */
    fun awaitIdle(timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        synchronized(lock) {
            while (count > 0) {
                val remainingMillis = (deadline - System.nanoTime()) / 1_000_000
                if (remainingMillis <= 0) return false
                lock.wait(remainingMillis)
            }
        }
        return true
    }
}
