package com.dansplugins.currencies.journal

import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.util.UUID

/**
 * The database side of the crash-safe coin moves (#332): the record that lets a restart finish, or
 * undo, a move that was cut off between the database and the player's saved data. Every method that
 * changes more than one row does so in one transaction.
 *
 * Tables are named through jOOQ's plain API rather than the generated classes so that this class
 * does not depend on the code generator having seen the V2 migration.
 */
class CoinLedger(private val dsl: DSLContext) {

    private val seqTable = DSL.table(DSL.name("currencies_purse_seq"))
    private val seqPlayer = DSL.field(DSL.name("currencies_purse_seq", "player_id"), String::class.java)
    private val seqValue = DSL.field(DSL.name("currencies_purse_seq", "seq"), Long::class.javaObjectType)

    private val opTable = DSL.table(DSL.name("currencies_mint_op"))
    private val opId = DSL.field(DSL.name("currencies_mint_op", "op_id"), String::class.java)
    private val opPlayer = DSL.field(DSL.name("currencies_mint_op", "player_id"), String::class.java)
    private val opCurrency = DSL.field(DSL.name("currencies_mint_op", "currency_id"), String::class.java)
    private val opAmount = DSL.field(DSL.name("currencies_mint_op", "amount"), Int::class.javaObjectType)
    private val opState = DSL.field(DSL.name("currencies_mint_op", "state"), String::class.java)
    private val opCreated = DSL.field(DSL.name("currencies_mint_op", "created"), Long::class.javaObjectType)

    private val balTable = DSL.table(DSL.name("currencies_balance"))
    private val balPlayer = DSL.field(DSL.name("currencies_balance", "player_id"), String::class.java)
    private val balCurrency = DSL.field(DSL.name("currencies_balance", "currency_id"), String::class.java)
    private val balVersion = DSL.field(DSL.name("currencies_balance", "version"), Int::class.javaObjectType)
    private val balBalance = DSL.field(DSL.name("currencies_balance", "balance"), Int::class.javaObjectType)

    private val curTable = DSL.table(DSL.name("currencies_currency"))
    private val curId = DSL.field(DSL.name("currencies_currency", "id"), String::class.java)
    private val curAmount = DSL.field(DSL.name("currencies_currency", "amount"), Int::class.javaObjectType)
    private val curVersion = DSL.field(DSL.name("currencies_currency", "version"), Int::class.javaObjectType)
    private val curStatus = DSL.field(DSL.name("currencies_currency", "status"), String::class.java)

    // ---- coinpurse -------------------------------------------------------------------------

    /** The newest coinpurse save recorded for [playerId]; 0 when none. */
    fun purseSeq(playerId: String): Long =
        dsl.select(seqValue).from(seqTable).where(seqPlayer.eq(playerId)).fetchOne(seqValue) ?: 0L

    /** The highest coinpurse save number recorded for any player; 0 when none. */
    fun newestPurseSeq(): Long = dsl.select(DSL.max(seqValue)).from(seqTable).fetchOne(0, Long::class.javaObjectType) ?: 0L

    /**
     * Stores [receipt]'s totals as [playerId]'s balances and records its number, in one
     * transaction, unless a save numbered the same or higher is already recorded: an older or
     * repeated save changes nothing. Returns whether it was written.
     */
    fun applyPurse(playerId: String, receipt: PurseReceipt): Boolean = dsl.transactionResult { cfg ->
        val tx = DSL.using(cfg)
        // The number is claimed first, with a conditional write: a concurrent save of the same player
        // waits on this row until we commit, and then finds its own number no longer the newest.
        val claimed = tx.update(seqTable).set(seqValue, receipt.seq)
            .where(seqPlayer.eq(playerId)).and(seqValue.lt(receipt.seq)).execute() == 1
        if (!claimed) {
            val exists = tx.fetchExists(tx.selectOne().from(seqTable).where(seqPlayer.eq(playerId)))
            if (exists) return@transactionResult false
            // Not caught: "false" means a newer save is stored, and the caller then lets the coinpurse be
            // opened from the balances. Any failure here, a row added by someone else at this very moment
            // included, must reach the caller as one, so that the save is tried again.
            tx.insertInto(seqTable).set(seqPlayer, playerId).set(seqValue, receipt.seq).execute()
        }
        for ((currency, total) in receipt.totals) setBalance(tx, playerId, currency, total.coerceAtLeast(0))
        true
    }

    private fun setBalance(tx: DSLContext, playerId: String, currencyId: String, total: Int) {
        val updated = tx.update(balTable)
            .set(balBalance, total)
            .set(balVersion, balVersion.plus(1))
            .where(balPlayer.eq(playerId)).and(balCurrency.eq(currencyId))
            .execute()
        if (updated == 0) {
            if (total == 0) return // a missing row already reads as zero
            tx.insertInto(balTable)
                .set(balPlayer, playerId).set(balCurrency, currencyId).set(balVersion, 1).set(balBalance, total)
                .execute()
        }
    }

    // ---- mints -----------------------------------------------------------------------------

    /** What [settleMintFromReceipt] did: nothing, marked a pending row done, or rebuilt a lost row and raised the minted total. */
    enum class Settlement { NOTHING, SETTLED, REBUILT }

    enum class Reservation { RESERVED, NOT_FOUND, INACTIVE, OVERFLOW }

    /**
     * Adds [amount] to the currency's minted total and records the mint as PENDING, in one
     * transaction: the total never counts coins that no row accounts for. Refuses, changing
     * nothing, for an unknown or retired currency or a total that would pass [Int.MAX_VALUE].
     */
    fun reserveMint(id: UUID, playerId: String, currencyId: String, amount: Int, now: Long): Reservation =
        dsl.transactionResult { cfg ->
            val tx = DSL.using(cfg)
            val updated = tx.update(curTable)
                .set(curAmount, curAmount.plus(amount))
                .set(curVersion, curVersion.plus(1))
                .where(curId.eq(currencyId)).and(curStatus.eq("ACTIVE")).and(curAmount.le(Int.MAX_VALUE - amount))
                .execute()
            if (updated == 0) {
                val status = tx.select(curStatus).from(curTable).where(curId.eq(currencyId)).fetchOne(curStatus)
                return@transactionResult when {
                    status == null -> Reservation.NOT_FOUND
                    status != "ACTIVE" -> Reservation.INACTIVE
                    else -> Reservation.OVERFLOW
                }
            }
            insertOp(tx, id, playerId, currencyId, amount, "PENDING", now)
            Reservation.RESERVED
        }

    private fun insertOp(tx: DSLContext, id: UUID, playerId: String, currencyId: String, amount: Int, state: String, now: Long) {
        tx.insertInto(opTable)
            .set(opId, id.toString()).set(opPlayer, playerId).set(opCurrency, currencyId)
            .set(opAmount, amount).set(opState, state).set(opCreated, now)
            .execute()
    }

    /** Marks a PENDING mint DONE: its coins are in the player's saved data. */
    fun completeMint(id: UUID) {
        dsl.update(opTable).set(opState, "DONE").where(opId.eq(id.toString())).and(opState.eq("PENDING")).execute()
    }

    /**
     * Settles a mint from its receipt: the coins are in the saved data, so the mint stands. A row
     * still PENDING becomes DONE. A row that is not there, because the database lost its last
     * commits in the crash, is rebuilt together with its share of the minted total. Returns what was done.
     */
    fun settleMintFromReceipt(playerId: String, receipt: MintReceipt, now: Long): Settlement = dsl.transactionResult { cfg ->
        val tx = DSL.using(cfg)
        val state = tx.select(opState).from(opTable).where(opId.eq(receipt.id.toString())).fetchOne(opState)
        when (state) {
            "DONE", "CREDITED" -> Settlement.NOTHING
            "PENDING" -> {
                tx.update(opTable).set(opState, "DONE").where(opId.eq(receipt.id.toString())).execute()
                Settlement.SETTLED
            }
            else -> {
                tx.update(curTable)
                    .set(curAmount, curAmount.plus(receipt.amount))
                    .set(curVersion, curVersion.plus(1))
                    .where(curId.eq(receipt.currencyId)).and(curAmount.le(Int.MAX_VALUE - receipt.amount))
                    .execute()
                insertOp(tx, receipt.id, playerId, receipt.currencyId, receipt.amount, "DONE", now)
                Settlement.REBUILT
            }
        }
    }

    /**
     * Gives a PENDING mint's coins to the player's coinpurse balance instead, and marks it
     * CREDITED, in one transaction. Used when the coins never reached the saved data. Returns
     * false if the row is not PENDING (settled meanwhile).
     */
    fun creditMintToPurse(id: UUID): Boolean = dsl.transactionResult { cfg ->
        val tx = DSL.using(cfg)
        val row = tx.select(opPlayer, opCurrency, opAmount).from(opTable)
            .where(opId.eq(id.toString())).and(opState.eq("PENDING")).fetchOne()
            ?: return@transactionResult false
        val player = row.get(opPlayer)
        val currency = row.get(opCurrency)
        val amount = row.get(opAmount)
        val existing = tx.select(balBalance).from(balTable).where(balPlayer.eq(player)).and(balCurrency.eq(currency)).fetchOne(balBalance)
        setBalance(tx, player, currency, Math.addExact(existing ?: 0, amount))
        tx.update(opTable).set(opState, "CREDITED").where(opId.eq(id.toString())).execute()
        true
    }

    /** PENDING mints of [playerId] recorded before [createdBefore]: left over from before a restart. */
    fun pendingMints(playerId: String, createdBefore: Long): List<PendingMint> =
        dsl.select(opId, opCurrency, opAmount, opCreated).from(opTable)
            .where(opPlayer.eq(playerId)).and(opState.eq("PENDING")).and(opCreated.lt(createdBefore))
            .fetch { PendingMint(UUID.fromString(it.get(opId)), it.get(opCurrency), it.get(opAmount), it.get(opCreated)) }

    /** The state of mint [id], or null if there is no row. For tests and diagnostics. */
    fun mintState(id: UUID): String? =
        dsl.select(opState).from(opTable).where(opId.eq(id.toString())).fetchOne(opState)

    /** Deletes settled mint rows recorded before [olderThan]. Receipts are forgotten long before this. */
    fun prune(olderThan: Long): Int =
        dsl.deleteFrom(opTable).where(opState.ne("PENDING")).and(opCreated.lt(olderThan)).execute()

    data class PendingMint(val id: UUID, val currencyId: String, val amount: Int, val createdMillis: Long)
}
