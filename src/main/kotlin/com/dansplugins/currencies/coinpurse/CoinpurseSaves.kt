package com.dansplugins.currencies.coinpurse

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks the players whose coinpurse is still being saved after it was closed.
 *
 * Closing a coinpurse saves its contents as the player's balance on an async task. A coinpurse
 * opened again before that save lands would be filled from the old balance, handing back coins the
 * player had just taken out. The coinpurse command refuses to open while a save is pending.
 *
 * A coinpurse is also saved while it is open (see CoinpurseSyncListener), so several saves of one
 * player's coinpurse can be in flight at once. Each save writes totals, so they must land in the
 * order their snapshots were taken: [ticket] numbers a snapshot, and [writeIfNewest] skips a save
 * whose snapshot is older than one already written.
 */
class CoinpurseSaves {

    private val pending = ConcurrentHashMap<UUID, Int>()
    private val idle = Object()
    private val tickets = AtomicLong()
    private val written = ConcurrentHashMap<UUID, Long>()
    private val writeLocks = ConcurrentHashMap<UUID, Any>()

    fun begin(playerId: UUID) {
        pending.merge(playerId, 1, Int::plus)
    }

    fun end(playerId: UUID) {
        pending.computeIfPresent(playerId) { _, count ->
            if (count > 1) return@computeIfPresent count - 1
            // Nothing of this player's is in flight. Every snapshot's ticket is taken after its
            // begin and before its end, so no older snapshot can still land: the ordering state is
            // no longer needed. Done inside the compute, which blocks a concurrent begin.
            written.remove(playerId)
            writeLocks.remove(playerId)
            null
        }
        synchronized(idle) { idle.notifyAll() }
    }

    fun isSaving(playerId: UUID): Boolean = pending.containsKey(playerId)

    /**
     * Numbers a coinpurse snapshot. Taken on the main thread when the snapshot is copied, after
     * [begin] for the save that will write it and before its [end]. That order is what lets [end]
     * forget a player once none of their saves is pending.
     */
    fun ticket(): Long = tickets.incrementAndGet()

    /** How many players have ordering state kept, for tests. Zero once their saves have all ended. */
    internal fun trackedPlayers(): Int = maxOf(written.size, writeLocks.size)

    /**
     * Runs [write], the save of the snapshot numbered [ticket], unless a newer snapshot of
     * [playerId]'s coinpurse has already been written. Saves of one player run one at a time.
     * Returns whether [write] ran.
     */
    fun writeIfNewest(playerId: UUID, ticket: Long, write: () -> Unit): Boolean {
        synchronized(writeLocks.computeIfAbsent(playerId) { Any() }) {
            if (ticket <= (written[playerId] ?: 0L)) return false
            // Marked first: an older snapshot must not land after this one, even if this one fails.
            written[playerId] = ticket
            write()
            return true
        }
    }

    /**
     * Waits up to [timeoutMillis] until the caller's own pending save, begun with [begin], is the
     * only one left for [playerId], and returns whether it is.
     */
    fun awaitOthers(playerId: UUID, timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        synchronized(idle) {
            while ((pending[playerId] ?: 0) > 1) {
                val remainingMillis = (deadline - System.nanoTime()) / 1_000_000
                if (remainingMillis <= 0) return false
                idle.wait(remainingMillis)
            }
        }
        return true
    }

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
