package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.item.isCoin
import com.dansplugins.currencies.item.isEmptyItem
import org.bukkit.ChatColor.RED
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryDragEvent

class InventoryDragListener(private val plugin: Currencies) : Listener {

    @EventHandler
    fun onInventoryDrag(event: InventoryDragEvent) {
        // Raw slots below the top inventory's size belong to it; the rest are the player's inventory
        if (event.rawSlots.none { it < event.inventory.size }) return
        val currencies = plugin.services.currencyService.currencies
        if (isCoinpurse(event.inventory)) {
            if (isEmptyItem(event.oldCursor) || currencies.isCoin(event.oldCursor)) return
            event.whoClicked.sendMessage("${RED}Only currencies can be kept in a coinpurse.")
            event.isCancelled = true
            return
        }
        val guard = CoinGuard.active(plugin, event.inventory.type) ?: return
        if (!currencies.isCoin(event.oldCursor)) return
        event.whoClicked.sendMessage("$RED${guard.message}")
        event.isCancelled = true
    }

}
