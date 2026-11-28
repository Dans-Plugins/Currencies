package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.item.isCoin
import org.bukkit.ChatColor.RED
import org.bukkit.Material
import org.bukkit.entity.Allay
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.LivingEntity
import org.bukkit.inventory.Merchant
import org.bukkit.event.Event.Result.DENY
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.block.Action.RIGHT_CLICK_AIR
import org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK
import org.bukkit.event.block.BlockDispenseEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerItemConsumeEvent

internal const val DISALLOW_ITEM_USE = "currencies.disallowItemUse"

/**
 * Blocks clicked with an item in hand that take the item and give back something else, or
 * nothing: composting, cooking on a campfire, potting, washing in a cauldron, charging an anchor,
 * filling a portal frame, dyeing a sign, unlocking a vault. Matched by name, as some do not exist
 * on every supported version.
 */
private val ITEM_TAKING_BLOCK_NAMES = setOf(
    "COMPOSTER", "CAMPFIRE", "SOUL_CAMPFIRE", "FLOWER_POT", "CAULDRON", "WATER_CAULDRON",
    "LAVA_CAULDRON", "POWDER_SNOW_CAULDRON", "RESPAWN_ANCHOR", "END_PORTAL_FRAME", "CAKE",
    "BEEHIVE", "BEE_NEST", "VAULT", "DECORATED_POT", "SPAWNER", "TRIAL_SPAWNER"
)

internal fun takesItemWhenClicked(material: Material): Boolean {
    val name = material.name
    return name in ITEM_TAKING_BLOCK_NAMES ||
        name.startsWith("POTTED_") ||
        name.endsWith("_CANDLE_CAKE") ||
        name.endsWith("SIGN")
}

/**
 * Keeps coins from being used up as items: eaten or drunk, thrown, fired from a dispenser, fed to
 * or used on a mob, or handed to a block that keeps or transforms it. A coin used that way is gone
 * while the currency's minted total still counts it. Placing a coin as a block is
 * [BlockPlaceListener]'s, under `disallowPlacement`.
 */
class CoinUseListener(private val plugin: Currencies) : Listener {

    private fun enabled() = plugin.config.getBoolean(DISALLOW_ITEM_USE)

    private fun isCoin(item: org.bukkit.inventory.ItemStack?) = plugin.services.currencyService.currencies.isCoin(item)

    @EventHandler
    fun onPlayerInteract(event: PlayerInteractEvent) {
        if (event.action != RIGHT_CLICK_AIR && event.action != RIGHT_CLICK_BLOCK) return
        if (!enabled()) return
        val item = event.item ?: return
        if (!isCoin(item)) return
        val block = event.clickedBlock
        if (event.action == RIGHT_CLICK_BLOCK && block != null && takesItemWhenClicked(block.type)) {
            event.setUseInteractedBlock(DENY)
            event.setUseItemInHand(DENY)
            event.player.sendMessage("${RED}You cannot use a currency here.")
            return
        }
        // A block item is placed rather than used; that is left to disallowPlacement.
        if (item.type.isBlock) return
        event.setUseItemInHand(DENY)
        event.player.sendMessage("${RED}You cannot use a currency.")
    }

    @EventHandler
    fun onPlayerItemConsume(event: PlayerItemConsumeEvent) {
        if (!enabled()) return
        if (!isCoin(event.item)) return
        event.player.sendMessage("${RED}You cannot use a currency.")
        event.isCancelled = true
    }

    @EventHandler
    fun onPlayerInteractEntity(event: PlayerInteractEntityEvent) {
        if (!enabled()) return
        val entity = event.rightClicked
        // Trading, dressing an armour stand and handing an item to an allay all keep the coin itself.
        if (entity !is LivingEntity || entity is Merchant || entity is ArmorStand || entity is Allay) return
        val item = event.player.inventory.getItem(event.hand)
        if (!isCoin(item)) return
        event.player.sendMessage("${RED}You cannot use a currency on that.")
        event.isCancelled = true
    }

    @EventHandler
    fun onBlockDispense(event: BlockDispenseEvent) {
        // A dropper only drops the coin, which keeps it whole; a dispenser fires, places or uses it.
        if (event.block.type != Material.DISPENSER) return
        if (!enabled()) return
        if (!isCoin(event.item)) return
        event.isCancelled = true
    }
}
