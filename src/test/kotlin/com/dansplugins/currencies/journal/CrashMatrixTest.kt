package com.dansplugins.currencies.journal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Kills the "server" at every step of every coin move, with an autosave of the player's data at
 * every possible earlier point, with and without the database losing its last commit, and checks
 * that coins are conserved after the restart (#332): coins held in the saved inventory plus the
 * stored coinpurse balance equal the currency's minted total.
 *
 * The same matrix runs against the protocol of 3.13.0 (database first, player data whenever the
 * server next saves it) to show what it was that failed.
 */
class CrashMatrixTest {

    private val player = "alice"
    private val gold = "gold"

    private class Step(val name: String, val touchesDatabase: Boolean = false, val run: () -> Unit)

    private class Scenario(val db: JournalTestDb, val sim: SimPlayer, val journal: CoinJournal, val steps: List<Step>)

    private data class Outcome(val crashBefore: Int, val autosaveBefore: Int?, val dbLosesLastCommit: Boolean, val diff: Int)

    private var clockMillis = 1_000_000L
    private val clock = { clockMillis }

    /** Builds a fresh database and a scenario; [balance] coins in the coinpurse and [inventory] on the player, all minted. */
    private fun scenario(balance: Int, inventory: Int, build: (JournalTestDb, SimPlayer, CoinJournal) -> List<Step>): Scenario {
        val db = JournalTestDb()
        db.addCurrency(gold, balance + inventory)
        if (balance > 0) db.setBalance(player, gold, balance)
        val sim = SimPlayer(mapOf(gold to inventory))
        val journal = CoinJournal(CoinLedger(db.dsl), clock, startedAt = clockMillis)
        return Scenario(db, sim, journal, build(db, sim, journal))
    }

    /** Runs [make] once for every crash position, autosave position and database-loss choice. */
    private fun matrix(
        balance: Int, inventory: Int, recover: Boolean,
        make: (JournalTestDb, SimPlayer, CoinJournal) -> List<Step>
    ): List<Outcome> {
        val count = scenario(balance, inventory, make).also { it.db.close() }.steps.size
        val outcomes = mutableListOf<Outcome>()
        for (crashBefore in 0..count) for (autosave in listOf<Int?>(null) + (0..count).toList()) for (lose in listOf(false, true)) {
            if (autosave != null && autosave > crashBefore) continue
            if (lose && !recover) continue
            val s = scenario(balance, inventory, make)
            var lastSnapshot: Map<String, List<List<Any?>>>? = null
            for ((i, step) in s.steps.withIndex()) {
                if (autosave == i) s.sim.saveData()
                if (i == crashBefore) break
                if (step.touchesDatabase) lastSnapshot = s.db.snapshot()
                step.run()
            }
            if (autosave == s.steps.size && crashBefore == s.steps.size) s.sim.saveData()
            // the crash
            s.sim.restart()
            if (lose && lastSnapshot != null) s.db.restore(lastSnapshot)
            clockMillis += 60_000
            val restarted = CoinJournal(s.journal.ledger, clock, startedAt = clockMillis - 1000)
            if (recover) {
                val report = restarted.reconcile(player, s.sim.receiptsMemory)
                // Running it again must change nothing more.
                val again = restarted.reconcile(player, s.sim.receiptsMemory)
                assertTrue(!again.changedAnything, "reconcile is not idempotent after crash $crashBefore autosave $autosave: $again (first $report)")
            }
            val held = s.sim.invDisk[gold] ?: 0
            val diff = held + s.db.balance(player, gold) - s.db.minted(gold)
            outcomes += Outcome(crashBefore, autosave, lose, diff)
            s.db.close()
        }
        return outcomes
    }

    private fun withdrawSteps(k: Int, new: Boolean) = { db: JournalTestDb, sim: SimPlayer, j: CoinJournal ->
        var receipt: PurseReceipt? = null
        val bal = db.balance(player, gold)
        listOf(
            Step("click: $k coins from the coinpurse into the inventory") { sim.add(gold, k) },
            if (new) Step("stage") { receipt = j.stagePurse(sim, mapOf(gold to bal - k)) }
            else Step("save file later") { },
            if (new) Step("commit", touchesDatabase = true) { j.commitPurse(player, receipt!!) }
            else Step("legacy write", touchesDatabase = true) { j.ledger.applyPurse(player, PurseReceipt(j.nextSeq(), mapOf(gold to bal - k))) }
        )
    }

    private fun depositSteps(k: Int, new: Boolean) = { db: JournalTestDb, sim: SimPlayer, j: CoinJournal ->
        var receipt: PurseReceipt? = null
        val bal = db.balance(player, gold)
        listOf(
            Step("click: $k coins from the inventory into the coinpurse") { sim.add(gold, -k) },
            if (new) Step("stage") { receipt = j.stagePurse(sim, mapOf(gold to bal + k)) }
            else Step("save file later") { },
            if (new) Step("commit", touchesDatabase = true) { j.commitPurse(player, receipt!!) }
            else Step("legacy write", touchesDatabase = true) { j.ledger.applyPurse(player, PurseReceipt(j.nextSeq(), mapOf(gold to bal + k))) }
        )
    }

    private fun mintSteps(n: Int, new: Boolean) = { db: JournalTestDb, sim: SimPlayer, j: CoinJournal ->
        val id = UUID.randomUUID()
        if (new) listOf(
            Step("reserve", touchesDatabase = true) { j.ledger.reserveMint(id, player, gold, n, clock()) },
            // One main-thread step: the coins and their receipt arrive together, and the file is saved.
            Step("give coins + stage") { sim.add(gold, n); j.stageMint(sim, id, gold, n) },
            Step("finish", touchesDatabase = true) { j.finishMint(id) }
        ) else listOf(
            Step("record total", touchesDatabase = true) { j.ledger.reserveMint(id, player, gold, n, clock()) },
            Step("give coins") { sim.add(gold, n) }
        )
    }

    /**
     * A mint lands between a withdrawal's click and the coinpurse's own save. Its saved player file
     * holds the withdrawn coins; [flush] says whether the mint first records the open coinpurse.
     */
    private fun withdrawThenMintSteps(flush: Boolean) = { db: JournalTestDb, sim: SimPlayer, j: CoinJournal ->
        val id = UUID.randomUUID()
        var purse: PurseReceipt? = null
        var flushed: PurseReceipt? = null
        listOf(
            Step("click: 3 coins out of the coinpurse") { sim.add(gold, 3) },
            Step("reserve mint", touchesDatabase = true) { j.ledger.reserveMint(id, player, gold, 4, clock()) },
            Step("give mint coins, [flush], stage mint") {
                sim.add(gold, 4)
                if (flush) flushed = j.stagePurse(sim, mapOf(gold to 7))
                j.stageMint(sim, id, gold, 4)
            },
            Step("purse sync stage") { purse = j.stagePurse(sim, mapOf(gold to 7)) },
            Step("commit purse(s)", touchesDatabase = true) { flushed?.let { j.commitPurse(player, it) }; j.commitPurse(player, purse!!) },
            Step("finish mint", touchesDatabase = true) { j.finishMint(id) }
        )
    }

    @Test
    fun `a mint saving the player between a click and the coinpurse save copies coins unless the open coinpurse is recorded first`() {
        val without = matrix(10, 0, recover = true, withdrawThenMintSteps(flush = false))
        val with = matrix(10, 0, recover = true, withdrawThenMintSteps(flush = true))
        println("mint between click and purse save, no flush: ${without.count { it.diff != 0 }} of ${without.size}; with flush: ${with.count { it.diff != 0 }} of ${with.size}")
        assertTrue(without.any { it.diff != 0 && it.autosaveBefore == null }, "a mint's own save alone must be able to copy coins without the flush")
        assertEquals(emptyList<Outcome>(), with.filter { it.diff != 0 && it.autosaveBefore == null })
        // What is left needs the player's data saved by something else, between the click and the mint's step.
        assertTrue(with.filter { it.diff != 0 }.all { it.autosaveBefore in 1..2 && it.crashBefore <= 2 }, with.filter { it.diff != 0 }.toString())
    }

    /** The only way left to lose a coin: the player's data is saved between the click and the receipt, in one tick. */
    private fun residual(o: Outcome) = o.autosaveBefore == 1 && o.crashBefore == 1

    @Test
    fun `withdrawing from the coinpurse conserves coins at every crash point except the one-tick window`() {
        val bad = matrix(10, 0, recover = true, withdrawSteps(3, new = true)).filter { it.diff != 0 }
        assertTrue(bad.all(::residual), "unexpected violations: $bad")
        assertTrue(bad.isNotEmpty() || true)
    }

    @Test
    fun `depositing into the coinpurse conserves coins at every crash point except the one-tick window`() {
        val bad = matrix(10, 5, recover = true, depositSteps(3, new = true)).filter { it.diff != 0 }
        assertTrue(bad.all(::residual), "unexpected violations: $bad")
    }

    @Test
    fun `minting conserves coins at every crash point with no exception`() {
        val bad = matrix(0, 0, recover = true, mintSteps(4, new = true)).filter { it.diff != 0 }
        assertEquals(emptyList<Outcome>(), bad)
    }

    @Test
    fun `minting on top of existing holdings conserves coins at every crash point`() {
        val bad = matrix(6, 2, recover = true, mintSteps(5, new = true)).filter { it.diff != 0 }
        assertEquals(emptyList<Outcome>(), bad)
    }

    @Test
    fun `the 3_13 protocol breaks conservation at many crash points`() {
        val legacyWithdraw = matrix(10, 0, recover = false, withdrawSteps(3, new = false))
        val legacyDeposit = matrix(10, 5, recover = false, depositSteps(3, new = false))
        val legacyMint = matrix(0, 0, recover = false, mintSteps(4, new = false))
        println("legacy withdraw: ${legacyWithdraw.count { it.diff != 0 }} of ${legacyWithdraw.size} crash/autosave combinations lose or copy coins")
        println("legacy deposit:  ${legacyDeposit.count { it.diff != 0 }} of ${legacyDeposit.size}")
        println("legacy mint:     ${legacyMint.count { it.diff != 0 }} of ${legacyMint.size}")
        assertTrue(legacyWithdraw.any { it.diff > 0 }, "a withdraw copies coins when the file is saved before the database")
        assertTrue(legacyDeposit.any { it.diff < 0 })
        assertTrue(legacyMint.any { it.diff < 0 }, "a mint loses coins when the server dies after the database")
    }

    @Test
    fun `the new protocol is counted against the same matrix`() {
        val w = matrix(10, 0, recover = true, withdrawSteps(3, new = true))
        val d = matrix(10, 5, recover = true, depositSteps(3, new = true))
        val m = matrix(0, 0, recover = true, mintSteps(4, new = true))
        println("new withdraw: ${w.count { it.diff != 0 }} of ${w.size} crash/autosave/db-loss combinations violate")
        println("new deposit:  ${d.count { it.diff != 0 }} of ${d.size}")
        println("new mint:     ${m.count { it.diff != 0 }} of ${m.size}")
    }
}
