package com.dansplugins.currencies.currency

import com.dansplugins.currencies.journal.CoinLedger
import com.dansplugins.factionsystem.failure.ServiceFailure
import com.dansplugins.factionsystem.failure.ServiceFailureType.NOT_FOUND
import com.dansplugins.factionsystem.failure.ServiceFailureType.RULES_VIOLATION
import dev.forkhandles.result4k.Failure
import io.mockk.every
import org.bukkit.inventory.ItemStack

/**
 * For a mocked [CurrencyService]: makes [CurrencyService.update] and [CurrencyService.rename] apply
 * their change to the currency [lookup] finds (by default the mock's own `getCurrency(id)`) and pass
 * the result to the mock's `save`, as the real service does on its first attempt. Tests can then
 * keep stubbing and verifying `save`.
 */
fun CurrencyService.stubUpdatesThroughSave(lookup: ((CurrencyId) -> Currency?)? = null) {
    val service = this
    every { service.update(any(), any()) } answers {
        val id = currencyIdArg(firstArg())
        val change = secondArg<(Currency) -> Currency>()
        val current = (if (lookup != null) lookup(id) else service.getCurrency(id))
            ?: return@answers Failure(ServiceFailure(NOT_FOUND, "There is no currency with id ${id.value}", IllegalStateException()))
        try {
            service.save(change(current))
        } catch (e: CurrencyUpdateRefusedException) {
            Failure(ServiceFailure(RULES_VIOLATION, e.message ?: "Refused", e))
        }
    }
    every { service.rename(any(), any(), any()) } answers {
        val newName = secondArg<String>()
        val renamedItem = thirdArg<(Currency) -> ItemStack?>()
        service.update(currencyIdArg(firstArg())) { it.copy(name = newName, item = renamedItem(it) ?: it.item) }
    }
}

/** mockk hands a value-class argument over either boxed or as its underlying value. */
private fun currencyIdArg(arg: Any): CurrencyId = arg as? CurrencyId ?: CurrencyId(arg as String)

/**
 * For a mocked [CurrencyService]: makes [CurrencyService.reserveMint] add the amount to the currency
 * [lookup] finds and pass the result to the mock's `save`, as a mint's total used to be saved, and
 * answer as the real one does for a retired, unknown or overflowing currency. A failing `save`
 * is thrown, as the database's exception would be.
 */
fun CurrencyService.stubReserveMintThroughSave() {
    val service = this
    every { service.reserveMint(any(), any(), any(), any()) } answers {
        val id = currencyIdArg(firstArg())
        val amount = arg<Int>(3)
        val current = service.getCurrency(id) ?: return@answers CoinLedger.Reservation.NOT_FOUND
        if (current.status != CurrencyStatus.ACTIVE) return@answers CoinLedger.Reservation.INACTIVE
        if (current.amount > Int.MAX_VALUE - amount) return@answers CoinLedger.Reservation.OVERFLOW
        when (val saved = service.save(current.copy(amount = current.amount + amount))) {
            is dev.forkhandles.result4k.Success -> CoinLedger.Reservation.RESERVED
            is Failure -> throw (saved.reason.cause ?: IllegalStateException(saved.reason.message))
        }
    }
}
