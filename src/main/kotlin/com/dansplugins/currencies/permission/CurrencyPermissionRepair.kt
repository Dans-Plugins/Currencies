package com.dansplugins.currencies.permission

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.currency.CurrencyStatus.ACTIVE
import dev.forkhandles.result4k.onFailure
import java.util.logging.Level.SEVERE
import java.util.logging.Level.WARNING

/**
 * Run once at startup. Sets up the faction permissions of any active currency whose faction holds
 * none of them, which is the state a failed `/currency create` could leave a currency in before
 * the faction was saved first (#254). Such a currency could not be minted, renamed, described or
 * retired by any role. The repair is additive only: it adds the permission names the faction lacks,
 * exactly as `/currency create` would have, and never changes or removes a currency, a balance or
 * any permission the faction already holds. A currency whose faction holds even one of its
 * permissions is left alone, since its permissions were set up and may since have been changed.
 *
 * Currency names shared by more than one currency are reported, not changed.
 */
class CurrencyPermissionRepair(private val plugin: Currencies) {

    fun run() {
        try {
            repairPermissions()
        } catch (e: Throwable) {
            // A repair that cannot run must never stop the plugin from enabling.
            plugin.logger.log(SEVERE, "Could not check currencies for missing faction permissions: $e", e)
        }
        reportDuplicateNames()
    }

    private fun repairPermissions() {
        val factionService = plugin.medievalFactions.services.factionService
        val permissions = plugin.factionPermissions
        var repaired = 0
        plugin.services.currencyService.getCurrencies(ACTIVE)
            .groupBy { it.factionId }
            .forEach { (factionId, currencies) ->
                val faction = factionService.getFaction(factionId) ?: return@forEach
                val orphans = currencies.filter { permissions.lacksCurrencyPermissions(faction, it.id) }
                if (orphans.isEmpty()) return@forEach
                val repairedFaction = orphans.fold(faction) { current, currency ->
                    permissions.withCurrencyPermissions(current, currency.id) ?: current
                }
                if (repairedFaction === faction) return@forEach
                factionService.save(repairedFaction).onFailure {
                    plugin.logger.log(SEVERE, "Failed to set up faction permissions for ${orphans.joinToString { it.name }} in ${faction.name}: ${it.reason.message}", it.reason.cause)
                    return@forEach
                }
                orphans.forEach { plugin.logger.info("Set up the missing faction permissions for currency ${it.name} (${it.id.value}) in ${faction.name}.") }
                repaired += orphans.size
            }
        if (repaired > 0) plugin.logger.info("Set up missing faction permissions for $repaired currencies.")
    }

    private fun reportDuplicateNames() {
        val duplicates = plugin.services.currencyService.duplicateNames()
        if (duplicates.isEmpty()) return
        duplicates.forEach { name ->
            val currencies = plugin.services.currencyService.getCurrenciesByName(name)
            plugin.logger.log(
                WARNING,
                "${currencies.size} currencies are named \"$name\" (IDs ${currencies.joinToString { it.id.value }}). " +
                    "Commands that look a currency up by name cannot tell them apart; use its ID, or rename one with /currency set name."
            )
        }
    }
}
