package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.item.refreshCoinNames
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority.MONITOR
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.player.PlayerJoinEvent
import java.util.logging.Level.WARNING

/**
 * Gives coins their currency's current display name (#182): those a player carries or keeps in
 * their ender chest when they join, and those in a container or their own inventory when they open
 * a container. Coins held by players online at a rename are updated by the rename itself. Only the
 * display name of coins recognised by their stored currency ID is changed.
 */
class CoinNameRefreshListener(private val plugin: Currencies) : Listener {

    @EventHandler(priority = MONITOR)
    fun onPlayerJoin(event: PlayerJoinEvent) {
        refreshPlayer(plugin, event.player)
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    fun onInventoryOpen(event: InventoryOpenEvent) {
        val currencies = plugin.services.currencyService.currencies
        try {
            if (!isCoinpurse(event.inventory)) refreshCoinNames(event.inventory, currencies)
            refreshCoinNames(event.player.inventory, currencies)
        } catch (e: Exception) {
            plugin.logger.log(WARNING, "Failed to update the names of coins: ${e.message}", e)
        }
    }

    companion object {
        /** Updates the coins [player] carries and keeps in their ender chest. Never throws. */
        fun refreshPlayer(plugin: Currencies, player: Player) {
            try {
                val currencies = plugin.services.currencyService.currencies
                refreshCoinNames(player.inventory, currencies)
                refreshCoinNames(player.enderChest, currencies)
            } catch (e: Exception) {
                plugin.logger.log(WARNING, "Failed to update the names of ${player.name}'s coins: ${e.message}", e)
            }
        }
    }
}
