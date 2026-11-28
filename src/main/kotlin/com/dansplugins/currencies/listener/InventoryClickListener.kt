package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.item.isCoin
import com.dansplugins.currencies.item.isEmptyItem
import org.bukkit.ChatColor.RED
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.inventory.ClickType.SWAP_OFFHAND
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.inventory.ItemStack

class InventoryClickListener(private val plugin: Currencies) : Listener {

    @EventHandler
    fun onInventoryClick(event: InventoryClickEvent) {
        val currencies = plugin.services.currencyService.currencies
        // A creative player's middle click copies the clicked stack onto the cursor: a coin copied
        // that way is a coin made from nothing, worth its amount once put in a coinpurse.
        if (event.action == InventoryAction.CLONE_STACK && currencies.isCoin(event.currentItem)) {
            event.whoClicked.sendMessage("${RED}You cannot copy a currency.")
            event.isCancelled = true
            return
        }
        if (isCoinpurse(event.inventory)) {
            onCoinpurseClick(event)
            return
        }
        val guard = CoinGuard.active(plugin, event.inventory.type) ?: return
        val items = buildList {
            add(event.currentItem)
            // Items that would be put into the clicked slot only matter when that slot is in the guarded inventory itself
            if (event.clickedInventory?.type == event.inventory.type) {
                addAll(itemsPutIntoClickedSlot(event))
            }
        }
        if (items.none { currencies.isCoin(it) }) return
        event.whoClicked.sendMessage("$RED${guard.message}")
        event.isCancelled = true
    }

    /**
     * Keeps everything but coins out of the coinpurse. Its contents become the player's balance
     * when it closes and anything else is dropped at their feet, so a non-coin put in would only
     * be thrown out again, onto the ground, wherever the player then is.
     */
    private fun onCoinpurseClick(event: InventoryClickEvent) {
        val currencies = plugin.services.currencyService.currencies
        val clickedTop = event.clickedInventory != null && event.clickedInventory == event.inventory
        val incoming = when {
            clickedTop -> itemsPutIntoClickedSlot(event)
            // Shift-clicking an item in the player's own inventory sends it into the coinpurse.
            event.clickedInventory != null && event.click.isShiftClick -> listOf(event.currentItem)
            else -> emptyList()
        }
        if (incoming.none { !isEmptyItem(it) && !currencies.isCoin(it) }) return
        event.whoClicked.sendMessage("${RED}Only currencies can be kept in a coinpurse.")
        event.isCancelled = true
    }

    private fun itemsPutIntoClickedSlot(event: InventoryClickEvent): List<ItemStack?> = buildList {
        add(event.cursor)
        if (event.hotbarButton >= 0) add(event.whoClicked.inventory.getItem(event.hotbarButton))
        if (event.click == SWAP_OFFHAND) add(event.whoClicked.inventory.itemInOffHand)
    }

}
