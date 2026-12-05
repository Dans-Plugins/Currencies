package com.dansplugins.currencies.currency

import com.dansplugins.currencies.Currencies
import com.dansplugins.factionsystem.faction.MfFactionId
import com.dansplugins.factionsystem.failure.OptimisticLockingFailureException
import com.dansplugins.factionsystem.failure.ServiceFailureType.CONFLICT
import com.dansplugins.factionsystem.failure.ServiceFailureType.NOT_FOUND
import com.dansplugins.factionsystem.failure.ServiceFailureType.RULES_VIOLATION
import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.mockk.mockk
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [CurrencyService.update], [CurrencyService.rename] and the cache, against a repository that
 * enforces optimistic locking as the jOOQ one does: a write is refused unless it was made from the
 * version stored.
 */
class CurrencyServiceUpdateTest {

    private val plugin = mockk<Currencies>(relaxed = true)
    private val gold = Currency(id = CurrencyId("gold"), factionId = MfFactionId("faction"), name = "Gold", item = mockk<ItemStack>())
    private val silver = Currency(id = CurrencyId("silver"), factionId = MfFactionId("faction"), name = "Silver", item = mockk<ItemStack>())

    /** Stores at version 1 on insert and refuses any write not made from the stored version. */
    private class LockingRepository(vararg initial: Currency) : CurrencyRepository {
        private val stored = initial.associate { it.id to it.copy(version = 1) }.toMutableMap()
        val writes = AtomicInteger()
        /** Runs after a write is stored and before it is returned, outside the repository's lock. */
        var afterWrite: ((Currency) -> Unit)? = null

        @Synchronized
        override fun getCurrencies(): List<Currency> = stored.values.toList()

        @Synchronized
        override fun getCurrency(id: CurrencyId): Currency? = stored[id]

        override fun upsert(currency: Currency): Currency {
            val saved = synchronized(this) {
                val existing = stored[currency.id]
                val saved = when {
                    existing == null -> currency.copy(version = 1)
                    existing.version == currency.version -> currency.copy(version = currency.version + 1)
                    else -> throw OptimisticLockingFailureException("Invalid version: ${currency.version}")
                }
                stored[currency.id] = saved
                writes.incrementAndGet()
                saved
            }
            afterWrite?.invoke(saved)
            return saved
        }

        /** A write made by something other than the service, such as another server on the same database. */
        @Synchronized
        fun writeElsewhere(id: CurrencyId, change: (Currency) -> Currency) {
            val existing = requireNotNull(stored[id])
            stored[id] = change(existing).copy(version = existing.version + 1)
        }
    }

    @Test
    fun `an update applies the change to the stored currency and caches the result`() {
        val repo = LockingRepository(gold)
        val service = CurrencyService(plugin, repo)

        val result = service.update(gold.id) { it.copy(amount = it.amount + 5) }

        val updated = (result as Success).value
        assertEquals(5, updated.amount)
        assertEquals(2, updated.version)
        assertEquals(updated, service.getCurrency(gold.id))
        assertEquals(updated, repo.getCurrency(gold.id))
    }

    /** A write the cache has not seen (another server, or a change saved around the cache) used to make every later change fail. */
    @Test
    fun `an update made over a write the cache has not seen re-reads the currency and keeps both changes`() {
        val repo = LockingRepository(gold)
        val service = CurrencyService(plugin, repo)
        repo.writeElsewhere(gold.id) { it.copy(description = "Struck elsewhere") }

        val result = service.update(gold.id) { it.copy(amount = it.amount + 3) }

        val updated = (result as Success).value
        assertEquals(3, updated.amount)
        assertEquals("Struck elsewhere", updated.description)
        assertEquals(3, updated.version)
    }

    @Test
    fun `a refused save re-reads the stored currency into the cache`() {
        val repo = LockingRepository(gold)
        val service = CurrencyService(plugin, repo)
        repo.writeElsewhere(gold.id) { it.copy(amount = 40) }

        val result = service.save(requireNotNull(service.getCurrency(gold.id)).copy(name = "Royal Gold"))

        assertEquals(CONFLICT, (result as Failure).reason.type)
        assertEquals(repo.getCurrency(gold.id), service.getCurrency(gold.id))
        assertEquals(40, service.getCurrency(gold.id)?.amount)
    }

    @Test
    fun `an update whose change refuses saves nothing and says why`() {
        val repo = LockingRepository(gold)
        val service = CurrencyService(plugin, repo)

        val result = service.update(gold.id) { throw CurrencyUpdateRefusedException("That currency is no longer active.") }

        val failure = (result as Failure).reason
        assertEquals(RULES_VIOLATION, failure.type)
        assertEquals("That currency is no longer active.", failure.cause.message)
        assertEquals(0, repo.writes.get())
    }

    @Test
    fun `an update of an unknown currency is not found`() {
        val service = CurrencyService(plugin, LockingRepository(gold))

        val result = service.update(CurrencyId("nope")) { it }

        assertEquals(NOT_FOUND, (result as Failure).reason.type)
    }

    @Test
    fun `an update that keeps conflicting gives up after a bounded number of attempts`() {
        val repo = LockingRepository(gold)
        val service = CurrencyService(plugin, repo)
        // Every attempt is beaten by a write made elsewhere just before it is saved.
        val attempts = AtomicInteger()
        val result = service.update(gold.id) {
            attempts.incrementAndGet()
            repo.writeElsewhere(gold.id) { c -> c.copy(description = "again") }
            it.copy(amount = it.amount + 1)
        }

        assertEquals(CONFLICT, (result as Failure).reason.type)
        assertEquals(CurrencyService.MAX_UPDATE_ATTEMPTS, attempts.get())
        assertEquals(0, repo.getCurrency(gold.id)?.amount)
    }

    /**
     * Mints, renames and description changes from many threads at once: every mint's coins are
     * counted in the minted total, and none is refused, however they interleave.
     */
    @Test
    fun `concurrent mints renames and description changes all land`() {
        val repo = LockingRepository(gold)
        val service = CurrencyService(plugin, repo)
        val threads = 8
        val mintsPerThread = 50
        val start = CountDownLatch(1)
        val failures = AtomicInteger()
        val executor = Executors.newFixedThreadPool(threads + 2)
        val minters = (1..threads).map {
            executor.submit {
                start.await()
                repeat(mintsPerThread) {
                    if (service.update(gold.id) { c -> c.copy(amount = c.amount + 1) } is Failure) failures.incrementAndGet()
                }
            }
        }
        val renamer = executor.submit {
            start.await()
            repeat(20) { i -> if (service.rename(gold.id, "Gold $i") is Failure) failures.incrementAndGet() }
        }
        val describer = executor.submit {
            start.await()
            repeat(20) { i -> if (service.update(gold.id) { c -> c.copy(description = "Issue $i") } is Failure) failures.incrementAndGet() }
        }
        start.countDown()
        (minters + renamer + describer).forEach { it.get(30, TimeUnit.SECONDS) }
        executor.shutdown()

        val stored = requireNotNull(repo.getCurrency(gold.id))
        assertEquals(0, failures.get())
        assertEquals(threads * mintsPerThread, stored.amount)
        assertEquals("Gold 19", stored.name)
        assertEquals("Issue 19", stored.description)
        assertEquals(stored, service.getCurrency(gold.id))
    }

    /** Updates racing writes made elsewhere still count every mint, each retried on top of the other writes. */
    @Test
    fun `concurrent updates racing writes made elsewhere lose no mint`() {
        val repo = LockingRepository(gold)
        val service = CurrencyService(plugin, repo)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(5)
        val minters = (1..4).map {
            executor.submit {
                start.await()
                repeat(50) {
                    // A refused mint would be refunded and the player told, never counted, so it is retried here.
                    while (service.update(gold.id) { c -> c.copy(amount = c.amount + 1) } is Failure) Unit
                }
            }
        }
        val elsewhere = executor.submit {
            start.await()
            repeat(30) { i -> repo.writeElsewhere(gold.id) { c -> c.copy(description = "Elsewhere $i") } }
        }
        start.countDown()
        (minters + elsewhere).forEach { it.get(30, TimeUnit.SECONDS) }
        executor.shutdown()

        assertEquals(200, repo.getCurrency(gold.id)?.amount)
        assertEquals("Elsewhere 29", repo.getCurrency(gold.id)?.description)
    }

    /**
     * Two saves finishing close together can reach the cache out of order. The older result used to
     * win, leaving the cache a version behind the database, and every later change made from the
     * cache was refused as a conflict until the server restarted.
     */
    @Test
    fun `an older save finishing last does not put the cache behind the database`() {
        val repo = LockingRepository(gold)
        val service = CurrencyService(plugin, repo)
        val firstStored = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        repo.afterWrite = { saved ->
            if (saved.version == 2) {
                firstStored.countDown()
                releaseFirst.await(10, TimeUnit.SECONDS)
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        val first = executor.submit<Any> { service.save(requireNotNull(service.getCurrency(gold.id)).copy(amount = 1)) }
        assertTrue(firstStored.await(10, TimeUnit.SECONDS))
        // The second save is made from what the first stored, and lands while the first is still returning.
        val second = service.save(requireNotNull(repo.getCurrency(gold.id)).copy(amount = 2))
        releaseFirst.countDown()
        first.get(10, TimeUnit.SECONDS)
        executor.shutdown()

        assertEquals(3, (second as Success).value.version)
        assertEquals(3, service.getCurrency(gold.id)?.version)
        assertEquals(2, service.getCurrency(gold.id)?.amount)
        // And the next change from the cache is not refused.
        assertTrue(service.update(gold.id) { it.copy(amount = it.amount + 1) } is Success)
    }

    @Test
    fun `a rename to a name another currency holds, ignoring case, is refused and saves nothing`() {
        val repo = LockingRepository(gold, silver)
        val service = CurrencyService(plugin, repo)

        val result = service.rename(gold.id, "SILVER")

        assertEquals(CONFLICT, (result as Failure).reason.type)
        assertEquals(0, repo.writes.get())
        assertEquals("Gold", service.getCurrency(gold.id)?.name)
    }

    @Test
    fun `a currency may be renamed to another capitalisation of its own name`() {
        val service = CurrencyService(plugin, LockingRepository(gold))

        val result = service.rename(gold.id, "GOLD")

        assertEquals("GOLD", (result as Success).value.name)
    }

    @Test
    fun `a rename and a creation of the same name at once cannot both succeed`() {
        repeat(20) {
            val repo = LockingRepository(gold)
            val service = CurrencyService(plugin, repo)
            val start = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            val rename = executor.submit<Boolean> { start.await(); service.rename(gold.id, "Copper") is Success }
            val create = executor.submit<Boolean> {
                start.await()
                service.create(Currency(factionId = MfFactionId("faction"), name = "copper", item = mockk())) is Success
            }
            start.countDown()
            val successes = listOf(rename.get(10, TimeUnit.SECONDS), create.get(10, TimeUnit.SECONDS)).count { it }
            executor.shutdown()

            assertEquals(1, successes)
            assertEquals(1, service.currencies.count { it.name.equals("copper", ignoreCase = true) })
        }
    }

    /** Live-tested on main: two renames to names differing only in case, in the same tick, both succeeded. */
    @Test
    fun `two renames at once to names differing only in case cannot both succeed`() {
        repeat(20) {
            val service = CurrencyService(plugin, LockingRepository(gold, silver))
            val start = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            val first = executor.submit<Boolean> { start.await(); service.rename(gold.id, "Doubloon") is Success }
            val second = executor.submit<Boolean> { start.await(); service.rename(silver.id, "DOUBLOON") is Success }
            start.countDown()
            val successes = listOf(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)).count { it }
            executor.shutdown()

            assertEquals(1, successes)
            assertEquals(1, service.currencies.count { it.name.equals("doubloon", ignoreCase = true) })
        }
    }
}
