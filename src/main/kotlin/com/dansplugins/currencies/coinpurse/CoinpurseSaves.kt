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

    fun begin(playerId: UUID) {
        pending.merge(playerId, 1, Int::plus)
    }

    fun end(playerId: UUID) {
        pending.computeIfPresent(playerId) { _, count -> if (count <= 1) null else count - 1 }
    }

    fun isSaving(playerId: UUID): Boolean = pending.containsKey(playerId)
}
