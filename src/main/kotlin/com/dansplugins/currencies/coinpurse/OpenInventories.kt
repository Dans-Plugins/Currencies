package com.dansplugins.currencies.coinpurse

import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView

/**
 * The top inventory of [player]'s open view, or null if it cannot be read.
 *
 * `InventoryView` is a class up to Minecraft 1.20.6 and an interface from 1.21, so a direct
 * `player.openInventory.topInventory` compiles to an instruction that fails with
 * `IncompatibleClassChangeError` on one side or the other. Calling the
 * method through reflection works on both.
 */
fun topInventoryOf(player: Player): Inventory? {
    val view: Any = player.openInventory
    return try {
        InventoryView::class.java.getMethod("getTopInventory").invoke(view) as? Inventory
    } catch (e: ReflectiveOperationException) {
        null
    }
}

/** Whether [player] currently has a coinpurse open. */
fun hasCoinpurseOpen(player: Player): Boolean = topInventoryOf(player)?.holder is CoinpurseInventoryHolder
