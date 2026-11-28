package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.balance.Balance
import com.dansplugins.currencies.coinpurse.CoinpurseInventoryHolder
import com.dansplugins.factionsystem.player.MfPlayerId
import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.factionsystem.failure.ServiceFailure
import com.dansplugins.factionsystem.failure.ServiceFailureType.CONFLICT
import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import org.bukkit.ChatColor.RED
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.inventory.ItemStack
import java.util.logging.Level.SEVERE

class InventoryCloseListener(private val plugin: Currencies) : Listener {

    @EventHandler
    fun onInventoryClose(event: InventoryCloseEvent) {
        val holder = event.inventory.holder
        if (holder !is CoinpurseInventoryHolder) return
        val player = event.player
        if (player !is Player) return
        // Copied here on the main thread, so the async save never reads a live inventory's stacks.
        val items = event.inventory.contents.filterNotNull().map { it.clone() }
        val playerUuid = player.uniqueId
        plugin.coinpurseSaves.begin(playerUuid)
        if (!plugin.isEnabled) {
            // While the plugin disables no task can be scheduled, so the save is made here and now.
            saveCoinpurse(player, items, dropOnMainThread = false)
            return
        }
        try {
            plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
                saveCoinpurse(player, items, dropOnMainThread = true)
            })
        } catch (e: Exception) {
            plugin.coinpurseSaves.end(playerUuid)
            throw e
        }
    }

    private fun saveCoinpurse(player: Player, items: List<ItemStack>, dropOnMainThread: Boolean) {
        try {
            val currencyService = plugin.services.currencyService
            val balanceService = plugin.services.balanceService
            val currencies = currencyService.currencies
            val itemsByCurrency = items.groupBy { item ->
                currencies.singleOrNull { currency -> currency.item.isSimilar(item) }
            }
            val newBalances = itemsByCurrency.mapValues { (_, items) ->
                items.sumOf { it.amount }
            }
            itemsByCurrency[null]?.let { notCoins ->
                val drop = Runnable { notCoins.forEach { player.world.dropItem(player.location, it) } }
                if (dropOnMainThread) plugin.server.scheduler.runTask(plugin, drop) else drop.run()
            }
            val playerId = MfPlayerId.fromBukkitPlayer(player)
            currencies.forEach { currency ->
                val newBalance = newBalances[currency] ?: 0
                try {
                    val failure = saveBalance(playerId, currency.id, newBalance) ?: return@forEach
                    player.sendMessage("${RED}Failed to save balance for ${currency.name}: ${failure.message}")
                    plugin.logger.log(SEVERE, "Failed to save balance: ${failure.message}. ${lostCoins(player, currency, newBalance)}", failure.cause)
                } catch (e: Exception) {
                    // One currency failing must not stop the others being saved.
                    player.sendMessage("${RED}Failed to save balance for ${currency.name}: ${e.message}")
                    plugin.logger.log(SEVERE, "Failed to save balance for ${currency.name} (${player.name}): ${e.message}. ${lostCoins(player, currency, newBalance)}", e)
                }
            }
        } catch (e: Exception) {
            player.sendMessage("${RED}Failed to save your coinpurse. The error has been logged for the server staff.")
            plugin.logger.log(SEVERE, "Failed to save the coinpurse of ${player.name}: ${e.message}", e)
        } finally {
            plugin.coinpurseSaves.end(player.uniqueId)
        }
    }

    /**
     * Stores [newBalance], the coinpurse's whole content of one currency, as the player's balance.
     * It is a total rather than a change, so on a version conflict (a write that landed since the
     * balance was read) it is simply written again over the latest version, up to
     * [MAX_SAVE_ATTEMPTS] times, instead of the coins in the coinpurse being lost. Returns the last
     * failure, or null once saved.
     */
    private fun saveBalance(playerId: MfPlayerId, currencyId: CurrencyId, newBalance: Int): ServiceFailure? {
        val balanceService = plugin.services.balanceService
        var failure: ServiceFailure? = null
        repeat(MAX_SAVE_ATTEMPTS) {
            val balance = balanceService.getBalance(playerId, currencyId)
                ?.copy(balance = newBalance)
                ?: Balance(playerId, currencyId, balance = newBalance)
            when (val result = balanceService.save(balance)) {
                is Success -> return null
                is Failure -> {
                    failure = result.reason
                    if (result.reason.type != CONFLICT) return result.reason
                }
            }
        }
        return failure
    }

    /** What a failed save cost the player, logged so that staff can restore it by hand. */
    private fun lostCoins(player: Player, currency: Currency, newBalance: Int) =
        "The coinpurse of ${player.name} (${player.uniqueId}) held $newBalance ${currency.name} (${currency.id.value}), " +
            "which were not saved; the stored balance is unchanged"

    private companion object {
        const val MAX_SAVE_ATTEMPTS = 3
    }

}
