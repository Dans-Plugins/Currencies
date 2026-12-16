package com.dansplugins.currencies.currency

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.journal.CoinLedger
import com.dansplugins.factionsystem.faction.MfFactionId
import com.dansplugins.factionsystem.failure.OptimisticLockingFailureException
import com.dansplugins.factionsystem.failure.ServiceFailure
import com.dansplugins.factionsystem.failure.ServiceFailureType
import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Result4k
import dev.forkhandles.result4k.mapFailure
import dev.forkhandles.result4k.resultFrom
import org.bukkit.inventory.ItemStack
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level

class CurrencyService(
    private val plugin: Currencies,
    private val repo: CurrencyRepository,
    private val ledger: CoinLedger? = null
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

    /**
     * Writes [currency] as given, refused with a [ServiceFailureType.CONFLICT] if it was read at a
     * version that is no longer stored. To change an existing currency, prefer [update], which
     * re-reads and retries instead of failing when another change landed first.
     */
    fun save(currency: Currency): Result4k<Currency, ServiceFailure> = resultFrom {
        val result = repo.upsert(currency)
        cache(result)
        return@resultFrom result
    }.mapFailure { exception ->
        if (exception is OptimisticLockingFailureException) refresh(currency.id)
        ServiceFailure(exception.toServiceFailureType(), "Service error: ${exception.message}", exception)
    }

    /**
     * Changes the stored currency [id] by applying [change] to its latest state and saving the
     * result. Changes to one currency are made one at a time, and when the database holds a newer
     * version than the cache (a write made elsewhere) the currency is re-read and [change] applied
     * again, up to [MAX_UPDATE_ATTEMPTS] times. So two changes made close together, such as a mint
     * and a rename, both land, each on top of the other, instead of the second failing or, worse,
     * overwriting the first from a stale copy.
     *
     * [change] may throw [CurrencyUpdateRefusedException] to save nothing; the failure then carries
     * it as its cause, with type [ServiceFailureType.RULES_VIOLATION]. An unknown [id] is a
     * [ServiceFailureType.NOT_FOUND].
     */
    fun update(id: CurrencyId, change: (Currency) -> Currency): Result4k<Currency, ServiceFailure> =
        synchronized(lockFor(id)) {
            var last: Result4k<Currency, ServiceFailure>? = null
            repeat(MAX_UPDATE_ATTEMPTS) {
                val current = getCurrency(id) ?: return@synchronized notFound(id)
                val changed = try {
                    change(current)
                } catch (e: CurrencyUpdateRefusedException) {
                    return@synchronized Failure(ServiceFailure(ServiceFailureType.RULES_VIOLATION, e.message ?: "Refused", e))
                }
                require(changed.id == id) { "An update may not change a currency's id" }
                val result = save(changed.copy(version = current.version))
                if (result !is Failure || result.reason.type != ServiceFailureType.CONFLICT) return@synchronized result
                // save() has re-read the stored currency into the cache; try again on top of it.
                last = result
            }
            requireNotNull(last)
        }

    /**
     * Adds [amount] to currency [id]'s minted total and records the mint as [opId] for [playerId],
     * in one database transaction (see [CoinLedger.reserveMint]), then refreshes the cached
     * currency. Done under the same lock as [update], so a mint and a rename both land. A mint
     * is a plain addition in the database, so it cannot conflict with another change to the
     * currency; an unreadable database throws.
     */
    fun reserveMint(id: CurrencyId, opId: UUID, playerId: String, amount: Int): CoinLedger.Reservation =
        synchronized(lockFor(id)) {
            val ledger = requireNotNull(ledger) { "no coin ledger" }
            val result = ledger.reserveMint(opId, playerId, id.value, amount, System.currentTimeMillis())
            if (result == CoinLedger.Reservation.RESERVED) refresh(id)
            result
        }

    /**
     * Renames currency [id] to [newName], unless another currency already holds that name (ignoring
     * case), in which case nothing is saved and the failure is a [ServiceFailureType.CONFLICT]. The
     * check and the save are made under the same lock as [create], so a rename and a creation (or
     * two renames) cannot both take one name. [renamedItem] is given the latest stored currency and
     * may return a new item for it (the coin renamed); null keeps the item as it is.
     */
    fun rename(
        id: CurrencyId,
        newName: String,
        renamedItem: (Currency) -> ItemStack? = { null }
    ): Result4k<Currency, ServiceFailure> = synchronized(nameLock) {
        if (currencies.any { it.id != id && it.name.equals(newName, ignoreCase = true) }) {
            val message = "There is already a currency named $newName"
            return@synchronized Failure(ServiceFailure(ServiceFailureType.CONFLICT, message, IllegalStateException(message)))
        }
        update(id) { it.copy(name = newName, item = renamedItem(it) ?: it.item) }
    }

    /**
     * Saves a new currency, unless its name is already taken (ignoring case), in which case nothing
     * is saved and the failure is a [ServiceFailureType.CONFLICT]. The check and the save are made
     * under one lock, so two creations of the same name at once cannot both succeed.
     */
    fun create(currency: Currency): Result4k<Currency, ServiceFailure> = synchronized(nameLock) {
        if (isNameTaken(currency.name)) {
            val message = "There is already a currency named ${currency.name}"
            return@synchronized Failure(ServiceFailure(ServiceFailureType.CONFLICT, message, IllegalStateException(message)))
        }
        save(currency)
    }

    private val nameLock = Any()
    private val locks = ConcurrentHashMap<CurrencyId, Any>()

    private fun lockFor(id: CurrencyId): Any = locks.computeIfAbsent(id) { Any() }

    /**
     * Puts [currency] in the cache unless the cache already holds a newer version. Two saves that
     * finish close together may reach this out of order; without the check the older one could win
     * and leave the cache behind the database, so that every later change from the cache was
     * refused as a conflict until a restart.
     */
    private fun cache(currency: Currency) {
        currenciesById.merge(currency.id, currency) { cached, saved -> if (saved.version >= cached.version) saved else cached }
    }

    /** Re-reads currency [id] from the database after a conflict, so the next attempt starts from what is stored. */
    fun refresh(id: CurrencyId) {
        try {
            repo.getCurrency(id)?.let(::cache)
        } catch (e: Exception) {
            plugin.logger.log(Level.WARNING, "Failed to re-read currency ${id.value} after a conflict: ${e.message}", e)
        }
    }

    private fun notFound(id: CurrencyId): Failure<ServiceFailure> {
        val message = "There is no currency with id ${id.value}"
        return Failure(ServiceFailure(ServiceFailureType.NOT_FOUND, message, IllegalStateException(message)))
    }

    private fun Exception.toServiceFailureType(): ServiceFailureType {
        return when (this) {
            is OptimisticLockingFailureException -> ServiceFailureType.CONFLICT
            else -> ServiceFailureType.GENERAL
        }
    }

    companion object {
        /** How many times [update] applies a change before giving up on repeated conflicts. */
        const val MAX_UPDATE_ATTEMPTS = 5
    }

}

/** Thrown by the change passed to [CurrencyService.update] to save nothing; [message] says why. */
class CurrencyUpdateRefusedException(message: String) : RuntimeException(message)