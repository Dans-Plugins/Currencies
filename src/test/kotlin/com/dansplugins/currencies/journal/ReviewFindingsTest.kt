package com.dansplugins.currencies.journal

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/** Independent review findings (curreview, 2026-12-15). */
class ReviewFindingsTest {
    private val db = JournalTestDb()
    private val alice = "alice"
    private var now = 10_000_000_000L

    @AfterEach fun close() = db.close()

    @Test
    fun `seeding from a database that cannot be read fails instead of carrying on with unchecked numbers`() {
        val dead = JournalTestDb().also { it.close() }
        org.junit.jupiter.api.Assertions.assertThrows(Exception::class.java) { CoinJournal(CoinLedger(dead.dsl), { now }).seedFromDatabase() }
    }

    @Test
    fun `receipts carry their owner, and a copied player file starts afresh`() {
        val a = SimPlayerOwned("alice", Receipts(PurseReceipt(5, mapOf("gold" to 9)), listOf(MintReceipt(UUID.randomUUID(), "gold", 1, now)), owner = "bob"))
        assertEquals("bob", Receipts.decode(a.receiptsMemory.encode()).owner)
        db.addCurrency("gold", 0)
        val journal = CoinJournal(CoinLedger(db.dsl), { now }, startedAt = now)
        journal.stagePurse(a, mapOf("gold" to 1))
        assertEquals("alice", a.receiptsMemory.owner)
        assertEquals(0, a.receiptsMemory.mints.size, "the other player's mint receipts must not stay in this file")
    }

    @Test
    fun `reconcile ignores a purse receipt written for another player`() {
        db.addCurrency("gold", 0)
        val journal = CoinJournal(CoinLedger(db.dsl), { now }, startedAt = now)
        val report = journal.reconcile(alice, Receipts(PurseReceipt(5, mapOf("gold" to 9)), owner = "bob"))
        assertEquals("bob", report.foreignOwner)
        assertEquals(0, db.balance(alice, "gold"))
    }

    @Test
    fun `a clock that went back since the last run does not make coinpurse saves vanish`() {
        db.addCurrency("gold", 10)
        val file = SimPlayer(mapOf("gold" to 0))
        val first = CoinJournal(CoinLedger(db.dsl), { now }, startedAt = now)
        assertTrue(first.commitPurse(alice, first.stagePurse(file, mapOf("gold" to 5))))
        // restart on a machine whose clock is an hour behind (NTP step, restored VM, new host)
        now -= 3_600_000
        val second = CoinJournal(CoinLedger(db.dsl), { now }, startedAt = now)
        second.seedFromDatabase()
        second.commitPurse(alice, second.stagePurse(file, mapOf("gold" to 2)))
        assertEquals(2, db.balance(alice, "gold"))
        // and after a crash the receipt still wins over the database
        val third = CoinJournal(CoinLedger(db.dsl), { now }, startedAt = now)
        third.seedFromDatabase()
        third.stagePurse(file, mapOf("gold" to 1)) // crash before commit
        assertTrue(third.reconcile(alice, file.receiptsMemory).purseApplied)
        assertEquals(1, db.balance(alice, "gold"))
    }

    @Test
    fun `minting in a loop does not grow the player's data without bound`() {
        db.addCurrency("gold", 0)
        val journal = CoinJournal(CoinLedger(db.dsl), { now }, startedAt = now)
        val file = SimPlayer(emptyMap())
        repeat(500) {
            val id = UUID.randomUUID()
            journal.ledger.reserveMint(id, alice, "gold", 1, now)
            journal.stageMint(file, id, "gold", 1)
            journal.finishMint(id)
        }
        assertTrue(file.receiptsMemory.mints.size <= CoinJournal.MAX_RECEIPTS, "size ${file.receiptsMemory.mints.size}")
    }

    @Test
    fun `a mint whose settling failed keeps its receipt, so a later restart cannot credit the coins twice`() {
        db.addCurrency("gold", 0)
        val journal = CoinJournal(CoinLedger(db.dsl), { now }, startedAt = now)
        val file = SimPlayer(emptyMap())
        val id = UUID.randomUUID()
        journal.ledger.reserveMint(id, alice, "gold", 5, now)
        file.add("gold", 5)
        journal.stageMint(file, id, "gold", 5) // finishMint never ran: the database was down
        now += 3 * CoinJournal.RECEIPT_RETENTION_MILLIS
        journal.stageMint(file, UUID.randomUUID(), "gold", 1) // later mint; used to drop the first receipt
        file.saveData(); file.restart()
        val next = CoinJournal(CoinLedger(db.dsl), { now + 1000 }, startedAt = now + 1000)
        val report = next.reconcile(alice, file.receiptsMemory)
        assertEquals(0, report.mintsCredited.size, "the coins are in the saved inventory; crediting them again copies them")
        assertEquals("DONE", next.ledger.mintState(id))
    }
}

class ReviewMigrationRerunTest {
    @Test
    fun `the V2 tables can be created again after a run that died part way`() {
        // Flyway on MySQL/MariaDB cannot roll DDL back: after repairing its history the script runs again.
        val sql = ReviewMigrationRerunTest::class.java.getResource(JournalTestDb.V2)!!.readText()
        JournalTestDb().use { db ->
            db.connection.createStatement().use { st ->
                // JournalTestDb already ran V2 once; running its tables again is the re-run
                sql.split(";").map(String::trim).filter(String::isNotEmpty).forEach { stmt ->
                    if (!stmt.startsWith("create index")) st.execute(stmt)
                }
            }
        }
    }
}

/** A player file whose receipts are [receiptsMemory] and which says it belongs to [owner]. */
class SimPlayerOwned(override val owner: String, var receiptsMemory: Receipts) : ReceiptFile {
    override fun read() = receiptsMemory
    override fun write(receipts: Receipts) { receiptsMemory = receipts }
    override fun saveData() {}
}
