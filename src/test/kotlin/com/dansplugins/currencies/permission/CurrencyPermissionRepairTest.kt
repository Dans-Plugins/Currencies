package com.dansplugins.currencies.permission

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.currency.CurrencyStatus.ACTIVE
import com.dansplugins.factionsystem.faction.MfFaction
import com.dansplugins.factionsystem.faction.MfFactionId
import com.dansplugins.factionsystem.failure.ServiceFailure
import com.dansplugins.factionsystem.failure.ServiceFailureType.GENERAL
import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.logging.Level.SEVERE
import java.util.logging.Level.WARNING

class CurrencyPermissionRepairTest {

    private val plugin = mockk<Currencies>(relaxed = true)
    private val currencyService = plugin.services.currencyService
    private val factionService = plugin.medievalFactions.services.factionService
    private val permissions = plugin.factionPermissions

    private val factionId = MfFactionId("faction")
    private val faction = mockk<MfFaction>(relaxed = true) { every { id } returns factionId }
    private val withGold = mockk<MfFaction>(relaxed = true)
    private val withGoldAndSilver = mockk<MfFaction>(relaxed = true)

    private val gold = Currency(id = CurrencyId("gold"), factionId = factionId, name = "Gold", item = mockk(relaxed = true))
    private val silver = Currency(id = CurrencyId("silver"), factionId = factionId, name = "Silver", item = mockk(relaxed = true))

    @BeforeEach
    fun setUp() {
        every { factionService.getFaction(factionId) } returns faction
        every { factionService.save(any()) } answers { Success(firstArg()) }
        every { currencyService.duplicateNames() } returns emptySet()
        every { permissions.lacksCurrencyPermissions(any(), any()) } returns false
    }

    @Test
    fun `an active currency whose faction holds none of its permissions has them set up`() {
        every { currencyService.getCurrencies(ACTIVE) } returns listOf(gold)
        every { permissions.lacksCurrencyPermissions(faction, gold.id) } returns true
        every { permissions.withCurrencyPermissions(faction, gold.id) } returns withGold

        CurrencyPermissionRepair(plugin).run()

        verify(exactly = 1) { factionService.save(withGold) }
    }

    @Test
    fun `every orphaned currency of one faction is set up in a single save`() {
        every { currencyService.getCurrencies(ACTIVE) } returns listOf(gold, silver)
        every { permissions.lacksCurrencyPermissions(faction, any()) } returns true
        every { permissions.withCurrencyPermissions(faction, gold.id) } returns withGold
        every { permissions.withCurrencyPermissions(withGold, silver.id) } returns withGoldAndSilver

        CurrencyPermissionRepair(plugin).run()

        verify(exactly = 1) { factionService.save(any()) }
        verify { factionService.save(withGoldAndSilver) }
    }

    @Test
    fun `a currency whose permissions were set up is left alone`() {
        every { currencyService.getCurrencies(ACTIVE) } returns listOf(gold)

        CurrencyPermissionRepair(plugin).run()

        verify(exactly = 0) { permissions.withCurrencyPermissions(any(), any()) }
        verify(exactly = 0) { factionService.save(any()) }
    }

    @Test
    fun `a currency whose faction no longer exists is left alone`() {
        every { currencyService.getCurrencies(ACTIVE) } returns listOf(gold)
        every { factionService.getFaction(factionId) } returns null

        CurrencyPermissionRepair(plugin).run()

        verify(exactly = 0) { factionService.save(any()) }
    }

    @Test
    fun `a failed save is logged and does not stop the plugin enabling`() {
        every { currencyService.getCurrencies(ACTIVE) } returns listOf(gold)
        every { permissions.lacksCurrencyPermissions(faction, gold.id) } returns true
        every { permissions.withCurrencyPermissions(faction, gold.id) } returns withGold
        every { factionService.save(any()) } returns Failure(ServiceFailure(GENERAL, "database unavailable", Exception("database unavailable")))

        CurrencyPermissionRepair(plugin).run()

        verify { plugin.logger.log(SEVERE, match<String> { it.startsWith("Failed to set up faction permissions for Gold") }, any<Throwable>()) }
    }

    @Test
    fun `an error, even a linkage error, is logged and does not stop the plugin enabling`() {
        every { currencyService.getCurrencies(ACTIVE) } returns listOf(gold)
        every { permissions.lacksCurrencyPermissions(faction, gold.id) } throws NoSuchMethodError("MfFaction.copy")

        CurrencyPermissionRepair(plugin).run()

        verify { plugin.logger.log(SEVERE, match<String> { it.startsWith("Could not check currencies") }, any<Throwable>()) }
    }

    @Test
    fun `currency names held by more than one currency are reported and not changed`() {
        val goldCoin = gold.copy(id = CurrencyId("gold-2"))
        every { currencyService.getCurrencies(ACTIVE) } returns listOf(gold, goldCoin)
        every { currencyService.duplicateNames() } returns setOf("gold")
        every { currencyService.getCurrenciesByName("gold") } returns listOf(gold, goldCoin)

        CurrencyPermissionRepair(plugin).run()

        verify { plugin.logger.log(WARNING, match<String> { it.startsWith("2 currencies are named \"gold\" (IDs gold, gold-2)") }) }
        verify(exactly = 0) { currencyService.save(any()) }
    }
}
