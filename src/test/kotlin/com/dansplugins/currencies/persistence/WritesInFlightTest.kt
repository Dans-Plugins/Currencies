package com.dansplugins.currencies.persistence

import com.dansplugins.currencies.coinpurse.CoinpurseSaves
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The waits the plugin makes while disabling, before it closes the connection pool. */
class WritesInFlightTest {

    @Test
    fun `with nothing in flight the wait returns at once`() {
        assertTrue(WritesInFlight().awaitIdle(0))
        assertTrue(CoinpurseSaves().awaitIdle(0))
    }

    @Test
    fun `the wait ends when the last write in flight ends`() {
        val writes = WritesInFlight()
        writes.begin()
        writes.begin()
        val executor = Executors.newSingleThreadScheduledExecutor()
        executor.schedule({ writes.end(); writes.end() }, 100, TimeUnit.MILLISECONDS)

        assertTrue(writes.awaitIdle(10_000))
        assertTrue(writes.isIdle)
        executor.shutdown()
    }

    @Test
    fun `the wait gives up after its timeout while a write is still in flight`() {
        val writes = WritesInFlight()
        writes.begin()

        assertFalse(writes.awaitIdle(50))
        assertFalse(writes.isIdle)
    }

    @Test
    fun `an unmatched end does not make the count negative`() {
        val writes = WritesInFlight()
        writes.end()
        writes.begin()

        assertFalse(writes.isIdle)
    }

    @Test
    fun `the coinpurse wait ends when the last pending save ends`() {
        val saves = CoinpurseSaves()
        val alice = UUID.randomUUID()
        val bob = UUID.randomUUID()
        saves.begin(alice)
        saves.begin(bob)
        val executor = Executors.newSingleThreadScheduledExecutor()
        executor.schedule({ saves.end(alice); saves.end(bob) }, 100, TimeUnit.MILLISECONDS)

        assertTrue(saves.awaitIdle(10_000))
        executor.shutdown()
    }

    @Test
    fun `the coinpurse wait gives up after its timeout while a save is pending`() {
        val saves = CoinpurseSaves()
        saves.begin(UUID.randomUUID())

        assertFalse(saves.awaitIdle(50))
    }

    /** A mint's coins for a player who left wait for the coinpurse save from their disconnect, so its total cannot overwrite them. */
    @Test
    fun `waiting for a player's other coinpurse saves ends when only the caller's own is left`() {
        val saves = CoinpurseSaves()
        val alice = UUID.randomUUID()
        saves.begin(alice) // the save from the disconnect
        saves.begin(alice) // the caller's own
        assertFalse(saves.awaitOthers(alice, 50))
        val executor = Executors.newSingleThreadScheduledExecutor()
        executor.schedule({ saves.end(alice) }, 100, TimeUnit.MILLISECONDS)

        assertTrue(saves.awaitOthers(alice, 10_000))
        assertTrue(saves.isSaving(alice))
        executor.shutdown()
    }
}
