package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.item.isCoin
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryMoveItemEvent

/** Stops hoppers, hopper minecarts and droppers feeding coins into a furnace, crafter, composter or other guarded block. */
class InventoryMoveItemListener(private val plugin: Currencies) : Listener {

    @EventHandler
    fun onInventoryMoveItem(event: InventoryMoveItemEvent) {
        CoinGuard.active(plugin, event.destination.type) ?: return
        if (!plugin.services.currencyService.currencies.isCoin(event.item)) return
        event.isCancelled = true
    }

}
