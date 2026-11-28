package com.dansplugins.currencies.currency

import com.dansplugins.currencies.item.toByteArray
import com.dansplugins.currencies.item.toItemStack
import com.dansplugins.currencies.jooq.Tables.CURRENCIES_CURRENCY
import com.dansplugins.currencies.jooq.tables.records.CurrenciesCurrencyRecord
import com.dansplugins.factionsystem.faction.MfFactionId
import com.dansplugins.factionsystem.failure.OptimisticLockingFailureException
import org.jooq.DSLContext
import org.jooq.exception.DataAccessException

class JooqCurrencyRepository(private val dsl: DSLContext) : CurrencyRepository {
    override fun getCurrencies(): List<Currency> =
        dsl.selectFrom(CURRENCIES_CURRENCY)
            .fetch()
            .map { it.toDomain() }

    override fun getCurrency(id: CurrencyId): Currency? =
        dsl.selectFrom(CURRENCIES_CURRENCY)
            .where(CURRENCIES_CURRENCY.ID.eq(id.value))
            .fetchOne()
            ?.toDomain()

    /**
     * Stores [currency]: over an existing row only while that row is still at [Currency.version],
     * or as a new row at version 1. A stale or future version is an
     * [OptimisticLockingFailureException] and changes nothing.
     *
     * As in [com.dansplugins.currencies.balance.JooqBalanceRepository.upsert], this is an `UPDATE`
     * and then, if no row matched, an `INSERT`: the single upsert statement it replaces let a
     * stale write through on MySQL and MariaDB as a silent no-op, losing a mint's minted total, a
     * rename or a retirement while reporting success.
     */
    override fun upsert(currency: Currency): Currency {
        val item = currency.item.toByteArray()
        val updated = dsl.update(CURRENCIES_CURRENCY)
            .set(CURRENCIES_CURRENCY.FACTION_ID, currency.factionId.value)
            .set(CURRENCIES_CURRENCY.NAME, currency.name)
            .set(CURRENCIES_CURRENCY.DESCRIPTION, currency.description)
            .set(CURRENCIES_CURRENCY.ITEM, item)
            .set(CURRENCIES_CURRENCY.AMOUNT, currency.amount)
            .set(CURRENCIES_CURRENCY.STATUS, currency.status.name)
            .set(CURRENCIES_CURRENCY.LEGACY_ID, currency.legacyId)
            .set(CURRENCIES_CURRENCY.VERSION, currency.version + 1)
            .where(CURRENCIES_CURRENCY.ID.eq(currency.id.value))
            .and(CURRENCIES_CURRENCY.VERSION.eq(currency.version))
            .execute()
        if (updated == 0) insert(currency, item)
        return getCurrency(currency.id).let(::requireNotNull)
    }

    private fun insert(currency: Currency, item: ByteArray) {
        if (exists(currency.id)) throw OptimisticLockingFailureException("Invalid version: ${currency.version}")
        try {
            dsl.insertInto(CURRENCIES_CURRENCY)
                .set(CURRENCIES_CURRENCY.ID, currency.id.value)
                .set(CURRENCIES_CURRENCY.VERSION, 1)
                .set(CURRENCIES_CURRENCY.FACTION_ID, currency.factionId.value)
                .set(CURRENCIES_CURRENCY.NAME, currency.name)
                .set(CURRENCIES_CURRENCY.DESCRIPTION, currency.description)
                .set(CURRENCIES_CURRENCY.ITEM, item)
                .set(CURRENCIES_CURRENCY.AMOUNT, currency.amount)
                .set(CURRENCIES_CURRENCY.STATUS, currency.status.name)
                .set(CURRENCIES_CURRENCY.LEGACY_ID, currency.legacyId)
                .execute()
        } catch (e: DataAccessException) {
            // Another writer inserted this currency between the check and the insert. Any other
            // refusal, such as a name another currency already holds, is rethrown unchanged.
            if (exists(currency.id)) throw OptimisticLockingFailureException("Invalid version: ${currency.version}", e)
            throw e
        }
    }

    private fun exists(id: CurrencyId) = dsl.fetchExists(
        dsl.selectOne().from(CURRENCIES_CURRENCY).where(CURRENCIES_CURRENCY.ID.eq(id.value))
    )

    private fun CurrenciesCurrencyRecord.toDomain() = Currency(
        id.let(::CurrencyId),
        version,
        factionId.let(::MfFactionId),
        name,
        description,
        item.toItemStack(),
        amount,
        status.let(CurrencyStatus::valueOf),
        legacyId
    )
}
