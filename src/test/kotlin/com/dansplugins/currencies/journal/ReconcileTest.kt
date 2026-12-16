package com.dansplugins.currencies.journal

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID

/** What a join does with the receipts in a player's file: crashes, repeats, and an administrator restoring old data. */
class ReconcileTest {
    private val db = JournalTestDb()
    private var now = 10_000_000L
    private val ledger = CoinLedger(db.dsl)
    private val journal = CoinJournal(ledger, { now }, startedAt = now)
    private val alice = "alice"

    @AfterEach
    fun close() = db.close()

    private fun restart(): CoinJournal { now += 1000; return CoinJournal(ledger, { now }, startedAt = now) }

    @Test
    fun `a coinpurse receipt the database never saw is written at the next join, once`() {
        db.addCurrency("gold", 10)
        db.setBalance(alice, "gold", 10)
        val file = SimPlayer(mapOf("gold" to 0))
        file.add("gold", 4)
        journal.stagePurse(file, mapOf("gold" to 6)) // crash: no commit
        file.restart()
        val next = restart()
        assertTrue(next.reconcile(alice, file.receiptsMemory).purseApplied)
        assertEquals(6, db.balance(alice, "gold"))
        assertFalse(next.reconcile(alice, file.receiptsMemory).changedAnything)
    }

    @Test
    fun `a mint cut off before the coins were saved puts them in the coinpurse, once`() {
        db.addCurrency("gold", 0)
        val id = UUID.randomUUID()
        ledger.reserveMint(id, alice, "gold", 5, now)
        val next = restart()
        val report = next.reconcile(alice, Receipts())
        assertEquals(listOf(id), report.mintsCredited.map { it.id })
        assertEquals(5, db.balance(alice, "gold"))
        assertFalse(next.reconcile(alice, Receipts()).changedAnything)
        assertEquals(5, db.balance(alice, "gold"))
    }

    @Test
    fun `a mint of the current run is left alone`() {
        db.addCurrency("gold", 0)
        ledger.reserveMint(UUID.randomUUID(), alice, "gold", 5, now + 10)
        assertFalse(journal.reconcile(alice, Receipts()).changedAnything)
        assertEquals(0, db.balance(alice, "gold"))
    }

    @Test
    fun `a mint whose coins were saved is settled and not credited`() {
        db.addCurrency("gold", 0)
        val id = UUID.randomUUID()
        ledger.reserveMint(id, alice, "gold", 5, now)
        val receipt = MintReceipt(id, "gold", 5, now)
        val report = restart().reconcile(alice, Receipts(mints = listOf(receipt)))
        assertEquals(1, report.mintsSettled)
        assertTrue(report.mintsCredited.isEmpty())
        assertEquals(0, db.balance(alice, "gold"))
        assertEquals("DONE", ledger.mintState(id))
    }

    /** The database lost its last commits (H2 flushes on a delay): the receipts in the file put them back. */
    @Test
    fun `a database that lost its last commits is brought forward from the receipts`() {
        db.addCurrency("gold", 0)
        db.setBalance(alice, "gold", 9)
        val before = db.snapshot()
        val file = SimPlayer(mapOf("gold" to 0))
        val id = UUID.randomUUID()
        ledger.reserveMint(id, alice, "gold", 5, now)
        file.add("gold", 5); journal.stageMint(file, id, "gold", 5)
        val purse = journal.stagePurse(file, mapOf("gold" to 4))
        journal.commitPurse(alice, purse)
        journal.finishMint(id)
        db.restore(before) // the crash took all of that back
        file.restart()
        restart().reconcile(alice, file.receiptsMemory)
        assertEquals(5, db.minted("gold"))
        assertEquals(4, db.balance(alice, "gold"))
        assertEquals("DONE", ledger.mintState(id))
    }

    @Test
    fun `a rebuilt mint reports the currency whose minted total was raised, so its cache can be refreshed`() {
        db.addCurrency("gold", 0)
        val report = restart().reconcile(alice, Receipts(mints = listOf(MintReceipt(UUID.randomUUID(), "gold", 5, now))))
        assertEquals(setOf("gold"), report.totalsRaised)
        val pending = UUID.randomUUID()
        ledger.reserveMint(pending, alice, "gold", 1, now)
        assertEquals(emptySet<String>(), restart().reconcile(alice, Receipts(mints = listOf(MintReceipt(pending, "gold", 1, now)))).totalsRaised)
    }

    @Test
    fun `an administrator restoring an older player file does not undo what the database already has`() {
        db.addCurrency("gold", 20)
        val file = SimPlayer(mapOf("gold" to 0))
        val old = journal.stagePurse(file, mapOf("gold" to 3))
        journal.commitPurse(alice, old)
        val oldFile = file.receiptsDisk
        val mintId = UUID.randomUUID()
        ledger.reserveMint(mintId, alice, "gold", 2, now)
        journal.stageMint(file, mintId, "gold", 2); journal.finishMint(mintId)
        val midFile = file.receiptsDisk
        val newer = journal.stagePurse(file, mapOf("gold" to 8))
        journal.commitPurse(alice, newer)
        val minted = db.minted("gold")
        // Restored from backups at two older points, and joined each time.
        for (restored in listOf(oldFile, midFile)) {
            restart().reconcile(alice, restored)
            assertEquals(8, db.balance(alice, "gold"), "an older coinpurse receipt must not roll the balance back")
            assertEquals(minted, db.minted("gold"), "a settled mint must not be counted twice")
        }
    }

    @Test
    fun `an administrator restoring an older database lets a newer player file bring it forward`() {
        db.addCurrency("gold", 0)
        val backup = db.snapshot()
        val file = SimPlayer(mapOf("gold" to 0))
        val id = UUID.randomUUID()
        ledger.reserveMint(id, alice, "gold", 5, now)
        file.add("gold", 5); journal.stageMint(file, id, "gold", 5); journal.finishMint(id)
        journal.commitPurse(alice, journal.stagePurse(file, mapOf("gold" to 0)))
        db.restore(backup)
        restart().reconcile(alice, file.receiptsDisk)
        assertEquals(5, db.minted("gold"))
    }

    @Test
    fun `a receipt from a file older than the rows kept for it is ignored, not counted again`() {
        db.addCurrency("gold", 100)
        val ancient = MintReceipt(UUID.randomUUID(), "gold", 7, now - CoinJournal.ROW_RETENTION_MILLIS - 1)
        val report = restart().reconcile(alice, Receipts(mints = listOf(ancient)))
        assertEquals(100, db.minted("gold"))
        assertEquals(0, report.mintsSettled)
        assertEquals(setOf(ancient.id), report.forget)
    }

    @Test
    fun `a mint still pending when its receipt has grown too old is not credited a second time`() {
        db.addCurrency("gold", 0)
        val id = UUID.randomUUID()
        ledger.reserveMint(id, alice, "gold", 5, now)
        val receipt = MintReceipt(id, "gold", 5, now) // the coins were saved; the crash cut off finishMint
        now += CoinJournal.ROW_RETENTION_MILLIS + 1   // and the player stayed away
        val report = restart().reconcile(alice, Receipts(mints = listOf(receipt)))
        assertEquals(setOf(id), report.forget)
        // The receipt is gone from the player's data now, so the next join has only the database to go by.
        val later = restart().reconcile(alice, Receipts())
        assertTrue(later.mintsCredited.isEmpty())
        assertEquals(0, db.balance(alice, "gold"))
        assertEquals("DONE", ledger.mintState(id))
    }

    @Test
    fun `settled receipts older than the retention are reported for removal, younger ones are kept`() {
        db.addCurrency("gold", 0)
        val old = MintReceipt(UUID.randomUUID(), "gold", 1, now - CoinJournal.RECEIPT_RETENTION_MILLIS - 1)
        val young = MintReceipt(UUID.randomUUID(), "gold", 1, now - 1000)
        val report = restart().reconcile(alice, Receipts(mints = listOf(old, young)))
        assertEquals(setOf(old.id), report.forget)
    }

    @Test
    fun `staging a receipt takes no database access at all`() {
        // A ledger on a closed database throws on any use: the main-thread half must never touch it.
        val dead = JournalTestDb().also { it.close() }
        val j = CoinJournal(CoinLedger(dead.dsl), { now })
        val file = SimPlayer(mapOf("gold" to 1))
        j.stagePurse(file, mapOf("gold" to 2))
        j.stageMint(file, UUID.randomUUID(), "gold", 3)
        assertEquals(1, file.receiptsDisk.mints.size)
        assertThrows(Exception::class.java) { j.commitPurse(alice, PurseReceipt(1, mapOf("gold" to 1))) }
    }

    @Test
    fun `old mint receipts are dropped from the file when a new mint is staged`() {
        val file = SimPlayer(emptyMap())
        val first = UUID.randomUUID()
        journal.stageMint(file, first, "gold", 1)
        journal.finishMint(first)
        now += CoinJournal.RECEIPT_RETENTION_MILLIS + 5
        journal.stageMint(file, UUID.randomUUID(), "gold", 1)
        assertEquals(1, file.receiptsMemory.mints.size)
    }

    @Test
    fun `sequence numbers rise even when the clock stands still or goes back`() {
        val a = journal.nextSeq(); now -= 5000; val b = journal.nextSeq(); val c = journal.nextSeq()
        assertTrue(a < b && b < c)
    }
}
