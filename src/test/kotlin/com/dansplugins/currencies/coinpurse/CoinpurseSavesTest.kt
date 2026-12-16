package com.dansplugins.currencies.coinpurse

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CoinpurseSavesTest {

    private val saves = CoinpurseSaves()
    private val player = UUID.randomUUID()

    @Test
    fun `tickets increase`() {
        val first = saves.ticket()
        assertTrue(saves.ticket() > first)
    }

    @Test
    fun `snapshots written in the order they were taken are all written`() {
        val written = mutableListOf<Int>()
        val first = saves.ticket()
        val second = saves.ticket()
        assertTrue(saves.writeIfNewest(player, first) { written += 1 })
        assertTrue(saves.writeIfNewest(player, second) { written += 2 })
        assertEquals(listOf(1, 2), written)
    }

    @Test
    fun `an older snapshot is not written after a newer one`() {
        val written = mutableListOf<Int>()
        val older = saves.ticket()
        val newer = saves.ticket()
        assertTrue(saves.writeIfNewest(player, newer) { written += 2 })
        assertFalse(saves.writeIfNewest(player, older) { written += 1 })
        assertEquals(listOf(2), written)
    }

    @Test
    fun `an older snapshot is not written after a newer one that failed`() {
        val older = saves.ticket()
        val newer = saves.ticket()
        assertThrows(IllegalStateException::class.java) {
            saves.writeIfNewest(player, newer) { throw IllegalStateException("database down") }
        }
        assertFalse(saves.writeIfNewest(player, older) { })
    }

    @Test
    fun `players are ordered separately`() {
        val other = UUID.randomUUID()
        val older = saves.ticket()
        val newer = saves.ticket()
        assertTrue(saves.writeIfNewest(player, newer) { })
        assertTrue(saves.writeIfNewest(other, older) { })
    }

    @Test
    fun `ordering state is dropped once a player has no pending saves`() {
        saves.begin(player)
        val first = saves.ticket()
        saves.begin(player)
        val second = saves.ticket()
        assertTrue(saves.writeIfNewest(player, second) { })
        saves.end(player)
        assertFalse(saves.writeIfNewest(player, first) { })
        assertEquals(1, saves.trackedPlayers())
        saves.end(player)
        assertEquals(0, saves.trackedPlayers())
        assertFalse(saves.isSaving(player))
    }

    @Test
    fun `a save begun after the state was dropped is ordered afresh`() {
        saves.begin(player)
        assertTrue(saves.writeIfNewest(player, saves.ticket()) { })
        saves.end(player)
        saves.begin(player)
        assertTrue(saves.writeIfNewest(player, saves.ticket()) { })
        saves.end(player)
        assertEquals(0, saves.trackedPlayers())
    }

    @Test
    fun `concurrent writes of one player land newest last and never overlap`() {
        val count = 200
        val pool = Executors.newFixedThreadPool(16)
        try {
            repeat(count) { saves.begin(player) }
            val tickets = List(count) { saves.ticket() }.shuffled()
            val start = CountDownLatch(1)
            val done = CountDownLatch(count)
            val inFlight = AtomicInteger()
            val overlaps = AtomicInteger()
            val failures = AtomicInteger()
            val landed = mutableListOf<Long>() // guarded by the per-player write lock
            tickets.forEach { ticket ->
                pool.execute {
                    try {
                        assertTrue(start.await(30, TimeUnit.SECONDS))
                        saves.writeIfNewest(player, ticket) {
                            if (inFlight.incrementAndGet() != 1) overlaps.incrementAndGet()
                            landed += ticket
                            Thread.yield()
                            inFlight.decrementAndGet()
                        }
                    } catch (e: Throwable) {
                        failures.incrementAndGet()
                    } finally {
                        saves.end(player)
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(60, TimeUnit.SECONDS))
            assertEquals(0, failures.get())
            assertEquals(0, overlaps.get())
            assertEquals(tickets.max(), landed.last())
            assertEquals(landed.sorted(), landed)
            assertFalse(saves.isSaving(player))
            assertTrue(saves.awaitIdle(1_000))
            assertEquals(0, saves.trackedPlayers())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `concurrent begin and end pairs across players leave nothing saving`() {
        val players = List(8) { UUID.randomUUID() }
        val perPlayer = 50
        val total = players.size * perPlayer
        val pool = Executors.newFixedThreadPool(16)
        try {
            val start = CountDownLatch(1)
            val done = CountDownLatch(total)
            val inFlight = players.associateWith { AtomicInteger() }
            val overlaps = AtomicInteger()
            val failures = AtomicInteger()
            players.flatMap { id -> List(perPlayer) { id } }.shuffled().forEach { id ->
                pool.execute {
                    try {
                        assertTrue(start.await(30, TimeUnit.SECONDS))
                        saves.begin(id)
                        try {
                            saves.writeIfNewest(id, saves.ticket()) {
                                if (inFlight.getValue(id).incrementAndGet() != 1) overlaps.incrementAndGet()
                                Thread.yield()
                                inFlight.getValue(id).decrementAndGet()
                            }
                        } finally {
                            saves.end(id)
                        }
                    } catch (e: Throwable) {
                        failures.incrementAndGet()
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue(done.await(60, TimeUnit.SECONDS))
            assertEquals(0, failures.get())
            assertEquals(0, overlaps.get())
            assertTrue(saves.awaitIdle(1_000))
            players.forEach { assertFalse(saves.isSaving(it)) }
            assertEquals(0, saves.trackedPlayers())
        } finally {
            pool.shutdownNow()
        }
    }
}
