package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.balance.Balance
import com.dansplugins.currencies.coinpurse.CoinpurseInventoryHolder
import com.dansplugins.factionsystem.player.MfPlayerId
import dev.forkhandles.result4k.onFailure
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
                try {
                    val newBalance = newBalances[currency] ?: 0
                    val balance = balanceService.getBalance(playerId, currency.id)
                        ?.copy(balance = newBalance)
                        ?: Balance(playerId, currency.id, balance = newBalance)
                    balanceService.save(balance).onFailure {
                        player.sendMessage("${RED}Failed to save balance for ${currency.name}: ${it.reason.message}")
                        plugin.logger.log(SEVERE, "Failed to save balance: ${it.reason.message}", it.reason.cause)
                        return@forEach
                    }
                } catch (e: Exception) {
                    // One currency failing must not stop the others being saved.
                    player.sendMessage("${RED}Failed to save balance for ${currency.name}: ${e.message}")
                    plugin.logger.log(SEVERE, "Failed to save balance for ${currency.name} (${player.name}): ${e.message}", e)
                }
            }
        } catch (e: Exception) {
            player.sendMessage("${RED}Failed to save your coinpurse. The error has been logged for the server staff.")
            plugin.logger.log(SEVERE, "Failed to save the coinpurse of ${player.name}: ${e.message}", e)
        } finally {
            plugin.coinpurseSaves.end(player.uniqueId)
        }
    }

}
