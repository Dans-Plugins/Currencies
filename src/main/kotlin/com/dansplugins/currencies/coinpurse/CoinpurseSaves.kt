package com.dansplugins.currencies.coinpurse

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks the players whose coinpurse is still being saved after it was closed.
 *
 * Closing a coinpurse saves its contents as the player's balance on an async task. A coinpurse
 * opened again before that save lands would be filled from the old balance, handing back coins the
 * player had just taken out. The coinpurse command refuses to open while a save is pending.
 */
class CoinpurseSaves {

    private val pending = ConcurrentHashMap<UUID, Int>()
    private val idle = Object()

    fun begin(playerId: UUID) {
        pending.merge(playerId, 1, Int::plus)
    }

    fun end(playerId: UUID) {
        pending.computeIfPresent(playerId) { _, count -> if (count <= 1) null else count - 1 }
        if (pending.isEmpty()) synchronized(idle) { idle.notifyAll() }
    }

    fun isSaving(playerId: UUID): Boolean = pending.containsKey(playerId)

    /**
     * Waits up to [timeoutMillis] for every pending save to finish, and returns whether they all
     * did. The plugin waits here while disabling, so that a save still running on an async thread
     * is not cut off by the connection pool closing under it, which would lose the coins it held.
     */
    fun awaitIdle(timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        synchronized(idle) {
            while (pending.isNotEmpty()) {
                val remainingMillis = (deadline - System.nanoTime()) / 1_000_000
                if (remainingMillis <= 0) return false
                idle.wait(remainingMillis)
            }
        }
        return true
    }
}
