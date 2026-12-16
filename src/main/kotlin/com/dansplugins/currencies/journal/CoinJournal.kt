package com.dansplugins.currencies.journal

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** A player's saved data, as far as the journal is concerned: the receipts it carries, and a way to write it to disk. */
interface ReceiptFile {
    /** Whose data this is, written into the receipts so that a copied player file is recognised. Null when unknown. */
    val owner: String? get() = null

    /** The receipts in the player's data as it is in memory now. */
    fun read(): Receipts

    /** Replaces the receipts in memory. Written to disk with the next save of the player's data. */
    fun write(receipts: Receipts)

    /**
     * Writes the player's data, inventory and receipts together, to disk. Throws
     * [PlayerDataSaveException] when it can tell the write did not reach the disk: the receipts are
     * then still in memory and go to disk with the next save.
     */
    fun saveData()
}

/** The player's data could not be written to disk, so the database must not be told it was. */
class PlayerDataSaveException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** The receipts of [file] as they stand, or none if they were written for another player (a copied player file). */
internal fun ReceiptFile.ownReceipts(): Receipts {
    val current = read()
    val me = owner
    return if (current.owner != null && me != null && current.owner != me) Receipts() else current
}

/**
 * The protocol that keeps coin moves exact across a crash (#332). The order of every move is the
 * same: the receipt joins the inventory change in memory in one step on the main thread, the
 * player's data is saved, and only then is the database brought up to date. Whichever way a crash
 * falls, the database either already agrees with the saved file or [reconcile] makes it so.
 *
 *  coinpurse save   inventory change -> [stagePurse] (receipt, save file) -> [commitPurse] (database)
 *  mint             [CoinLedger.reserveMint] (database) -> give coins -> [stageMint] -> [finishMint]
 *
 * [startedAt] is when this server run began: a mint still PENDING from before it was cut off by a
 * crash; one from after it is still running.
 */
class CoinJournal(
    val ledger: CoinLedger,
    private val clock: () -> Long = System::currentTimeMillis,
    val startedAt: Long = clock()
) {
    private val lastSeq = AtomicLong()

    /** Mints this run settled in the database: only their receipts may be dropped from a player's data by [stageMint]. */
    private val settledHere: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    /**
     * Raises the sequence counter above every number the database holds, so a clock that went back
     * since the last run (NTP step, restored machine, new host) cannot number a save below the
     * newest one stored, which [CoinLedger.applyPurse] would then ignore. Called once when the
     * plugin enables. A failure is not caught: the plugin then fails to enable, because saves numbered without the database's newest number could be ignored silently.
     */
    fun seedFromDatabase() {
        val newest = ledger.newestPurseSeq()
        lastSeq.updateAndGet { maxOf(it, newest) }
    }

    /** A number for a coinpurse save: larger than every earlier one, in this run and, by the clock, in earlier runs. */
    fun nextSeq(): Long = lastSeq.updateAndGet { maxOf(it + 1, clock()) }

    /**
     * Main thread, right after the inventory change: records the coinpurse's contents as [totals] in
     * the player's data and saves it. Returns the receipt for [commitPurse].
     */
    fun stagePurse(file: ReceiptFile, totals: Map<String, Int>): PurseReceipt {
        val receipt = PurseReceipt(nextSeq(), totals)
        file.write(file.ownReceipts().withPurse(receipt).withOwner(file.owner))
        file.saveData()
        return receipt
    }

    /** Async: writes the coinpurse's contents to the database. False when a newer save is already there. */
    fun commitPurse(playerId: String, receipt: PurseReceipt): Boolean = ledger.applyPurse(playerId, receipt)

    /** Main thread, in the same step that gives the coins: records the mint in the player's data and saves it. */
    fun stageMint(file: ReceiptFile, id: UUID, currencyId: String, amount: Int): MintReceipt {
        val now = clock()
        val receipt = MintReceipt(id, currencyId, amount, now)
        // Receipts of earlier mints that are old enough and known to be settled are dropped here too,
        // so that a player who mints all day does not grow their player file. One whose row may still
        // be PENDING stays: dropping it would let a later join credit the same coins again.
        val base = file.ownReceipts()
        val dropped = base.mints.filter { now - it.createdMillis > RECEIPT_RETENTION_MILLIS && it.id in settledHere }.map { it.id }.toSet()
        var mints = base.mints.filter { it.id !in dropped } + receipt
        // A player who mints in a loop would otherwise grow their file, and every save of it, by a
        // receipt per command. Settled ones are only needed for the moment after the database commit,
        // so the oldest of them go first; one not yet settled is never dropped.
        val overflow = mints.size - MAX_RECEIPTS
        val trimmed = if (overflow > 0) mints.filter { it.id in settledHere }.take(overflow).map { it.id }.toSet() else emptySet()
        mints = mints.filter { it.id !in trimmed }
        file.write(base.copy(mints = mints).withOwner(file.owner))
        settledHere.removeAll(dropped + trimmed)
        file.saveData()
        return receipt
    }

    /** Async: the coins are saved with the player, so the mint is settled. */
    fun finishMint(id: UUID) { ledger.completeMint(id); settledHere.add(id) }

    /** What [reconcile] did, for the log and for the player. */
    data class Report(
        val purseApplied: Boolean = false,
        val mintsSettled: Int = 0,
        val mintsCredited: List<CoinLedger.PendingMint> = emptyList(),
        /** Receipts that are settled and old enough to leave the player's data. */
        val forget: Set<UUID> = emptySet(),
        /** Currencies whose minted total was raised in the database, so a cached copy is out of date. */
        val totalsRaised: Set<String> = emptySet(),
        /** Set when the receipts were written for another player (a copied player file): they were ignored and should be removed. */
        val foreignOwner: String? = null
    ) {
        val changedAnything: Boolean get() = purseApplied || mintsSettled > 0 || mintsCredited.isNotEmpty()
    }

    /**
     * Brings the database in line with what the player's saved data says, when they join (or the
     * plugin starts with them online). Idempotent: running it again, or after a crash inside it,
     * changes nothing more. Run it before the player can open their coinpurse.
     *
     *  - the coinpurse receipt is newer than the database's: write its totals
     *  - a mint receipt: the coins are saved, so settle the mint (rebuilding a row the database lost)
     *  - a mint still PENDING from before this run that no receipt covers: the coins never reached
     *    the saved data, so they are credited to the player's coinpurse
     */
    fun reconcile(playerId: String, received: Receipts): Report {
        val now = clock()
        // Receipts carry the player they were written for. A player file copied to another account
        // (an admin's copy, a UUID migration) must not write the original's coinpurse into this one.
        val foreign = received.owner?.takeIf { it != playerId }
        val receipts = if (foreign != null) Receipts() else received
        val purseApplied = receipts.purse?.let { ledger.applyPurse(playerId, it) } ?: false
        var settled = 0
        // A receipt older than the rows kept for it (say, in a player file restored from an old
        // backup) must not rebuild a row that was long since pruned: its mint was settled ages ago.
        // A row still PENDING (cut off by a crash, and the player stayed away since) is never pruned and
        // is settled all the same: the receipt is dropped below, and the next join would credit the coins again.
        val (stale, live) = receipts.mints.partition { now - it.createdMillis > ROW_RETENTION_MILLIS }
        stale.forEach { ledger.completeMint(it.id) }
        val raised = mutableSetOf<String>()
        for (mint in live) when (ledger.settleMintFromReceipt(playerId, mint, now)) {
            CoinLedger.Settlement.NOTHING -> Unit
            CoinLedger.Settlement.SETTLED -> settled++
            CoinLedger.Settlement.REBUILT -> { settled++; raised += mint.currencyId }
        }
        val covered = receipts.mints.map { it.id }.toSet()
        val credited = ledger.pendingMints(playerId, startedAt).filter { it.id !in covered }
            .filter { ledger.creditMintToPurse(it.id) }
        val forget = (stale + live.filter { now - it.createdMillis > RECEIPT_RETENTION_MILLIS }).map { it.id }.toSet()
        return Report(purseApplied, settled, credited, forget, raised, foreign)
    }

    companion object {
        /** Most mint receipts kept in a player's data once the settled ones have been trimmed. */
        const val MAX_RECEIPTS = 64

        /**
         * How long a mint receipt stays in the player's data. It is only needed until the database
         * has the mint on disk, which H2 does within a second, so an hour is generous. Rows are
         * kept 30 days, which is what protects against a receipt coming back in a restored file.
         */
        const val RECEIPT_RETENTION_MILLIS = 60L * 60 * 1000
        const val ROW_RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000
    }
}
