package com.dansplugins.currencies.currency

import com.dansplugins.currencies.Currencies
import com.dansplugins.factionsystem.faction.MfFactionId
import com.dansplugins.factionsystem.failure.OptimisticLockingFailureException
import com.dansplugins.factionsystem.failure.ServiceFailure
import com.dansplugins.factionsystem.failure.ServiceFailureType
import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result4k
import dev.forkhandles.result4k.mapFailure
import dev.forkhandles.result4k.resultFrom
import java.util.concurrent.ConcurrentHashMap

class CurrencyService(
    private val plugin: Currencies,
    private val repo: CurrencyRepository
) {

    private val currenciesById: MutableMap<CurrencyId, Currency> = ConcurrentHashMap()
    val currencies: List<Currency>
        get() = currenciesById.values.toList()

    init {
        plugin.logger.info("Loading currencies...")
        val startTime = System.currentTimeMillis()
        currenciesById.putAll(repo.getCurrencies().associateBy { it.id })
        plugin.logger.info("${currenciesById.size} currencies loaded (${System.currentTimeMillis() - startTime}ms)")
    }

    fun getCurrency(id: CurrencyId): Currency? = currenciesById[id]

    fun getCurrency(name: String): Currency? = currencies.singleOrNull { it.name.equals(name, ignoreCase = true) }

    /** Every currency named [name], ignoring case. More than one only on data written before names were reserved. */
    fun getCurrenciesByName(name: String): List<Currency> = currencies.filter { it.name.equals(name, ignoreCase = true) }

    /** Whether any currency, of any status, is named [name], ignoring case. Unlike [getCurrency], true when several are. */
    fun isNameTaken(name: String): Boolean = currencies.any { it.name.equals(name, ignoreCase = true) }

    /** Names, lower-cased, that more than one currency holds. */
    fun duplicateNames(): Set<String> =
        currencies.groupBy { it.name.lowercase() }.filterValues { it.size > 1 }.keys

    fun getCurrencies(factionId: MfFactionId): List<Currency> = currencies.filter { it.factionId == factionId }

    fun getCurrencies(status: CurrencyStatus): List<Currency> = currencies.filter { it.status == status }

    fun save(currency: Currency): Result4k<Currency, ServiceFailure> = resultFrom {
        val result = repo.upsert(currency)
        currenciesById[currency.id] = result
        return@resultFrom result
    }.mapFailure { exception ->
        ServiceFailure(exception.toServiceFailureType(), "Service error: ${exception.message}", exception)
    }

    /**
     * Saves a new currency, unless its name is already taken (ignoring case), in which case nothing
     * is saved and the failure is a [ServiceFailureType.CONFLICT]. The check and the save are made
     * under one lock, so two creations of the same name at once cannot both succeed.
     */
    fun create(currency: Currency): Result4k<Currency, ServiceFailure> = synchronized(createLock) {
        if (isNameTaken(currency.name)) {
            val message = "There is already a currency named ${currency.name}"
            return@synchronized Failure(ServiceFailure(ServiceFailureType.CONFLICT, message, IllegalStateException(message)))
        }
        save(currency)
    }

    private val createLock = Any()

    private fun Exception.toServiceFailureType(): ServiceFailureType {
        return when (this) {
            is OptimisticLockingFailureException -> ServiceFailureType.CONFLICT
            else -> ServiceFailureType.GENERAL
        }
    }

}