package com.dansplugins.currencies.balance

import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.jooq.Tables.CURRENCIES_BALANCE
import com.dansplugins.currencies.jooq.tables.records.CurrenciesBalanceRecord
import com.dansplugins.factionsystem.failure.OptimisticLockingFailureException
import com.dansplugins.factionsystem.player.MfPlayerId
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException

class JooqBalanceRepository(private val dsl: DSLContext) : BalanceRepository {
    override fun getBalance(playerId: MfPlayerId, currencyId: CurrencyId): Balance? =
        dsl.selectFrom(CURRENCIES_BALANCE)
            .where(CURRENCIES_BALANCE.PLAYER_ID.eq(playerId.value))
            .and(CURRENCIES_BALANCE.CURRENCY_ID.eq(currencyId.value))
            .fetchOne()
            ?.toDomain()

    override fun getBalances(playerId: MfPlayerId): List<Balance> =
        dsl.selectFrom(CURRENCIES_BALANCE)
            .where(CURRENCIES_BALANCE.PLAYER_ID.eq(playerId.value))
            .fetch()
            .map { it.toDomain() }

    /**
     * Stores [balance]: over an existing row only while that row is still at [Balance.version], or
     * as a new row at version 1. Anything else is an [OptimisticLockingFailureException] and changes
     * nothing.
     *
     * This is a plain `UPDATE ... WHERE version = ?` followed, when no row matched, by an `INSERT`,
     * rather than one `INSERT ... ON CONFLICT DO UPDATE ... WHERE`. For MySQL and MariaDB, jOOQ
     * renders that statement as `ON DUPLICATE KEY UPDATE col = CASE WHEN version = ? ...`, and the
     * MariaDB driver the plugin ships reports the rows such a statement *found* rather than
     * changed: a write from a stale version reported one row and was silently dropped. An
     * `UPDATE` whose `WHERE` matches nothing reports zero rows under either counting.
     */
    override fun upsert(balance: Balance): Balance {
        val updated = dsl.update(CURRENCIES_BALANCE)
            .set(CURRENCIES_BALANCE.BALANCE, balance.balance)
            .set(CURRENCIES_BALANCE.VERSION, balance.version + 1)
            .where(CURRENCIES_BALANCE.PLAYER_ID.eq(balance.playerId.value))
            .and(CURRENCIES_BALANCE.CURRENCY_ID.eq(balance.currencyId.value))
            .and(CURRENCIES_BALANCE.VERSION.eq(balance.version))
            .execute()
        if (updated == 0) insert(balance)
        return getBalance(balance.playerId, balance.currencyId).let(::requireNotNull)
    }

    private fun insert(balance: Balance) {
        if (exists(balance)) throw OptimisticLockingFailureException("Invalid version: ${balance.version}")
        try {
            dsl.insertInto(CURRENCIES_BALANCE)
                .set(CURRENCIES_BALANCE.PLAYER_ID, balance.playerId.value)
                .set(CURRENCIES_BALANCE.CURRENCY_ID, balance.currencyId.value)
                .set(CURRENCIES_BALANCE.VERSION, 1)
                .set(CURRENCIES_BALANCE.BALANCE, balance.balance)
                .execute()
        } catch (e: DataAccessException) {
            // Another writer inserted the row between the check and the insert.
            if (exists(balance)) throw OptimisticLockingFailureException("Invalid version: ${balance.version}", e)
            throw e
        }
    }

    private fun exists(balance: Balance) = dsl.fetchExists(
        dsl.selectOne().from(CURRENCIES_BALANCE)
            .where(CURRENCIES_BALANCE.PLAYER_ID.eq(balance.playerId.value))
            .and(CURRENCIES_BALANCE.CURRENCY_ID.eq(balance.currencyId.value))
    )

    private fun CurrenciesBalanceRecord.toDomain() = Balance(
        playerId.let(::MfPlayerId),
        currencyId.let(::CurrencyId),
        version,
        balance
    )
}
