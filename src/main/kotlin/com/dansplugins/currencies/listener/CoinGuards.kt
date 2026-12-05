package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.coinpurse.CoinpurseInventoryHolder
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory

/**
 * A kind of inventory coins are kept out of, the config switch that does so, and what the player
 * is told.
 *
 * Inventory types are matched by name rather than by enum constant: several (`CRAFTER`,
 * `SMITHING_NEW`) do not exist on every supported Minecraft version, and a reference to a missing
 * constant fails when the class loads.
 */
internal enum class CoinGuard(val configKey: String, val message: String, val inventoryTypeNames: Set<String>) {
    SMELTING(
        "currencies.disallowSmelting",
        "You can't smelt a currency.",
        setOf("FURNACE", "BLAST_FURNACE", "SMOKER")
    ),

    /** The crafting grids are covered by [PrepareItemCraftListener]; the crafter crafts without that event (1.21). */
    CRAFTING(
        "currencies.disallowCrafting",
        "You cannot use currencies when crafting.",
        setOf("CRAFTER")
    ),

    /**
     * Blocks that use up, transform or copy the item put in: a cartography table copies a map
     * coin, a stonecutter, loom, smithing table, grindstone or enchanting table turns it into
     * another item, and a brewing stand, beacon, villager or composter consumes it.
     */
    WORKSTATIONS(
        "currencies.disallowWorkstations",
        "You cannot use a currency here.",
        setOf(
            "SMITHING", "SMITHING_NEW", "STONECUTTER", "LOOM", "CARTOGRAPHY", "GRINDSTONE",
            "ENCHANTING", "BREWING", "BEACON", "MERCHANT", "COMPOSTER"
        )
    );

    fun isEnabled(plugin: Currencies): Boolean = plugin.config.getBoolean(configKey)

    companion object {
        /** The guard for inventories of [type] that is switched on, or null when coins may go in. */
        fun active(plugin: Currencies, type: InventoryType?): CoinGuard? {
            val name = type?.name ?: return null
            return values().firstOrNull { name in it.inventoryTypeNames && it.isEnabled(plugin) }
        }
    }
}

/**
 * Whether [inventory] is a coinpurse. A coinpurse is a chest-type inventory, so the holder (which
 * Paper builds as a snapshot for block inventories) is only asked for chest-type inventories.
 */
internal fun isCoinpurse(inventory: Inventory?): Boolean =
    inventory != null && inventory.type == InventoryType.CHEST && inventory.holder is CoinpurseInventoryHolder
