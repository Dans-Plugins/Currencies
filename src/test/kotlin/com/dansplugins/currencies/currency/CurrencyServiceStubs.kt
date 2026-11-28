package com.dansplugins.currencies.currency

import com.dansplugins.currencies.item.renamedCoinItem
import com.dansplugins.factionsystem.failure.ServiceFailure
import com.dansplugins.factionsystem.failure.ServiceFailureType.NOT_FOUND
import com.dansplugins.factionsystem.failure.ServiceFailureType.RULES_VIOLATION
import dev.forkhandles.result4k.Failure
import io.mockk.every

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
    every { service.rename(any(), any()) } answers {
        val newName = secondArg<String>()
        // Mirrors CurrencyService.rename, coin item rename included (#182).
        service.update(currencyIdArg(firstArg())) { it.copy(name = newName, item = renamedCoinItem(it, newName) ?: it.item) }
    }
}

/** mockk hands a value-class argument over either boxed or as its underlying value. */
private fun currencyIdArg(arg: Any): CurrencyId = arg as? CurrencyId ?: CurrencyId(arg as String)
