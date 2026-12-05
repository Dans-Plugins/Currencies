package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.currency.CurrencyStatus.RETIRED
import com.dansplugins.factionsystem.event.faction.FactionDisbandEvent
import com.dansplugins.factionsystem.faction.MfFactionId
import dev.forkhandles.result4k.onFailure
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority.MONITOR
import org.bukkit.event.Listener
import java.util.logging.Level.SEVERE

class FactionDisbandListener(private val plugin: Currencies) : Listener {

    /**
     * Medieval Factions fires this before the faction is deleted, and another plugin may cancel it.
     * At MONITOR, skipping cancelled events, the currencies are only retired once the disband is
     * certain to go ahead. Retiring only stops minting: no currency or balance is deleted, and
     * coins and coinpurses keep their value.
     */
    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    fun onFactionDisband(event: FactionDisbandEvent) {
        val factionId = event.factionId
        // Medieval Factions can fire this on the main thread (a faction disbanded for lack of
        // power), where database writes would stall the tick; they are moved to an async task then.
        if (plugin.server.isPrimaryThread) {
            plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable { retireCurrencies(factionId) })
        } else {
            retireCurrencies(factionId)
        }
    }

    private fun retireCurrencies(factionId: MfFactionId) {
        val currencyService = plugin.services.currencyService
        currencyService.getCurrencies(factionId).forEach { currency ->
            if (currency.status != RETIRED) {
                try {
                    currencyService.update(currency.id) { it.copy(status = RETIRED) }.onFailure {
                        plugin.logger.log(SEVERE, "Failed to retire currency ${currency.name} (${currency.id.value}) of disbanded faction ${factionId.value}: ${it.reason.message}", it.reason.cause)
                        return@forEach
                    }
                } catch (e: Exception) {
                    plugin.logger.log(SEVERE, "Failed to retire currency ${currency.name} (${currency.id.value}) of disbanded faction ${factionId.value}: ${e.message}", e)
                }
            }
        }
    }

}