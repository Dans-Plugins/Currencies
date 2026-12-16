package com.dansplugins.currencies.journal

import com.dansplugins.currencies.journal.CoinLedger.Reservation
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class CoinLedgerTest {
    private val db = JournalTestDb()
    private val ledger = CoinLedger(db.dsl)
    private val alice = "alice"

    @AfterEach
    fun close() = db.close()

    @Test
    fun `a coinpurse save writes every total and its number together`() {
        db.addCurrency("gold", 20)
        db.setBalance(alice, "gold", 9)
        assertTrue(ledger.applyPurse(alice, PurseReceipt(5, mapOf("gold" to 4, "silver" to 3))))
        assertEquals(4, db.balance(alice, "gold"))
        assertEquals(3, db.balance(alice, "silver"))
        assertEquals(5L, ledger.purseSeq(alice))
    }

    @Test
    fun `a save that is not newer than the recorded one changes nothing`() {
        db.addCurrency("gold", 20)
        assertTrue(ledger.applyPurse(alice, PurseReceipt(5, mapOf("gold" to 4))))
        assertFalse(ledger.applyPurse(alice, PurseReceipt(5, mapOf("gold" to 99))))
        assertFalse(ledger.applyPurse(alice, PurseReceipt(3, mapOf("gold" to 99))))
        assertEquals(4, db.balance(alice, "gold"))
        assertTrue(ledger.applyPurse(alice, PurseReceipt(6, mapOf("gold" to 1))))
        assertEquals(1, db.balance(alice, "gold"))
    }

    @Test
    fun `two saves of the same player racing leave the newest one that succeeded`() {
        db.addCurrency("gold", 100)
        val pool = org.h2.jdbcx.JdbcConnectionPool.create(db.url, "", "")
        val racing = CoinLedger(org.jooq.impl.DSL.using(pool, org.jooq.SQLDialect.H2, org.jooq.conf.Settings().withRenderSchema(false)))
        val executor = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val tasks = (1..40).map { n -> n to executor.submit<Boolean> { start.await(); runCatching { racing.applyPurse(alice, PurseReceipt(n.toLong(), mapOf("gold" to n))) }.getOrDefault(false) } }
        start.countDown()
        val won = tasks.filter { it.second.get() }.map { it.first }
        executor.shutdown()
        // Whatever order they ran in, the stored number is the newest one that went through, and
        // the balance is that save's own: a save never lands over a newer one.
        assertEquals(won.max().toLong(), ledger.purseSeq(alice))
        assertEquals(won.max(), db.balance(alice, "gold"))
        pool.dispose()
    }

    @Test
    fun `a zero total for a player with no row does not create one`() {
        db.addCurrency("gold", 1)
        ledger.applyPurse(alice, PurseReceipt(1, mapOf("gold" to 0)))
        assertEquals(0, db.balance(alice, "gold"))
        assertEquals(0, db.snapshot().getValue("currencies_balance").size)
    }

    @Test
    fun `a reserved mint raises the minted total and is recorded as pending`() {
        db.addCurrency("gold", 10)
        val id = UUID.randomUUID()
        assertEquals(Reservation.RESERVED, ledger.reserveMint(id, alice, "gold", 5, 100L))
        assertEquals(15, db.minted("gold"))
        assertEquals("PENDING", ledger.mintState(id))
    }

    @Test
    fun `a mint of a retired, unknown or overflowing currency changes nothing`() {
        db.addCurrency("gone", 10, status = "RETIRED")
        db.addCurrency("big", Int.MAX_VALUE - 2)
        assertEquals(Reservation.INACTIVE, ledger.reserveMint(UUID.randomUUID(), alice, "gone", 1, 1L))
        assertEquals(Reservation.NOT_FOUND, ledger.reserveMint(UUID.randomUUID(), alice, "nope", 1, 1L))
        assertEquals(Reservation.OVERFLOW, ledger.reserveMint(UUID.randomUUID(), alice, "big", 3, 1L))
        assertEquals(Reservation.RESERVED, ledger.reserveMint(UUID.randomUUID(), alice, "big", 2, 1L))
        assertEquals(Int.MAX_VALUE, db.minted("big"))
        assertEquals(10, db.minted("gone"))
        assertEquals(1, db.snapshot().getValue("currencies_mint_op").size)
    }

    @Test
    fun `the minted total and the record are one transaction`() {
        db.addCurrency("gold", 10)
        // Make the record's insert fail: the total must not stay raised.
        db.connection.createStatement().use { it.execute("drop table `currencies_mint_op`") }
        runCatching { ledger.reserveMint(UUID.randomUUID(), alice, "gold", 5, 1L) }
        assertEquals(10, db.minted("gold"))
    }

    @Test
    fun `crediting a pending mint to the coinpurse is done once`() {
        db.addCurrency("gold", 10)
        db.setBalance(alice, "gold", 4)
        val id = UUID.randomUUID()
        ledger.reserveMint(id, alice, "gold", 5, 1L)
        assertTrue(ledger.creditMintToPurse(id))
        assertFalse(ledger.creditMintToPurse(id))
        assertEquals(9, db.balance(alice, "gold"))
        assertEquals("CREDITED", ledger.mintState(id))
    }

    @Test
    fun `settling from a receipt marks a pending row done and rebuilds a lost one once`() {
        db.addCurrency("gold", 10)
        val pending = UUID.randomUUID()
        ledger.reserveMint(pending, alice, "gold", 5, 1L)
        assertEquals(CoinLedger.Settlement.SETTLED, ledger.settleMintFromReceipt(alice, MintReceipt(pending, "gold", 5, 1L), 2L))
        assertEquals("DONE", ledger.mintState(pending))
        assertEquals(15, db.minted("gold"))

        val lost = MintReceipt(UUID.randomUUID(), "gold", 7, 1L)
        assertEquals(CoinLedger.Settlement.REBUILT, ledger.settleMintFromReceipt(alice, lost, 2L))
        assertEquals(22, db.minted("gold"))
        assertEquals(CoinLedger.Settlement.NOTHING, ledger.settleMintFromReceipt(alice, lost, 3L))
        assertEquals(22, db.minted("gold"))
        assertEquals("DONE", ledger.mintState(lost.id))
    }

    @Test
    fun `only pending mints from before the cut-off are listed, and settled rows can be pruned`() {
        db.addCurrency("gold", 100)
        val old = UUID.randomUUID(); val fresh = UUID.randomUUID(); val done = UUID.randomUUID()
        ledger.reserveMint(old, alice, "gold", 1, 10L)
        ledger.reserveMint(fresh, alice, "gold", 1, 500L)
        ledger.reserveMint(done, alice, "gold", 1, 10L); ledger.completeMint(done)
        assertEquals(listOf(old), ledger.pendingMints(alice, 100L).map { it.id })
        assertEquals(1, ledger.prune(100L))
        assertNull(ledger.mintState(done))
        assertEquals("PENDING", ledger.mintState(old))
    }

    /** "False" means a newer save is stored. An error on a player's first save must not be mistaken for that. */
    @Test
    fun `a first save that the database refuses for any other reason throws`() {
        JournalTestDb().use { db ->
            db.connection.createStatement().use { it.execute("alter table `currencies_purse_seq` add constraint `refuse` check (`seq` < 0)") }
            org.junit.jupiter.api.Assertions.assertThrows(org.jooq.exception.DataAccessException::class.java) {
                CoinLedger(db.dsl).applyPurse("alice", PurseReceipt(5, mapOf("gold" to 1)))
            }
        }
    }
}
