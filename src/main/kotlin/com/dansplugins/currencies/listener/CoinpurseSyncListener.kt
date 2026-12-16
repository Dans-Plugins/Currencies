package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.coinpurse.CoinpurseInventoryHolder
import com.dansplugins.currencies.coinpurse.topInventoryOf
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority.MONITOR
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.inventory.Inventory
import java.util.UUID

/**
 * Saves an open coinpurse shortly after its player changes anything while it is open.
 *
 * A coinpurse is filled from the stored balance and was only saved back when it closed. Coins
 * taken out of an open coinpurse were therefore in two places at once: in the player's inventory
 * and still in the stored balance. If the server saved the player's inventory (Paper autosaves
 * players every few minutes) and then crashed before the coinpurse closed, the player kept the
 * coins and got them back in the coinpurse too. Saving the open coinpurse [DELAY_TICKS] after a
 * change shrinks that window from the whole time the coinpurse is open to about a second.
 *
 * Changes are batched: one save per player per [DELAY_TICKS], from the coinpurse's contents at
 * that moment, including a coinpurse closed and opened again within that time. The save then
 * writes the player's data too, so the stored balance and the saved inventory stay a few ticks
 * apart at most, as they do when a coinpurse closes. They are two separate writes, so a crash
 * between them can still be off by the coins moved in that last change.
 */
class CoinpurseSyncListener(
    private val plugin: Currencies,
    private val closeListener: InventoryCloseListener
) : Listener {

    /** Players with a save already scheduled. Only touched on the main thread. */
    private val scheduled = HashSet<UUID>()

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    fun onInventoryClick(event: InventoryClickEvent) {
        changed(event.whoClicked as? Player ?: return, event.inventory)
    }

    @EventHandler(priority = MONITOR, ignoreCancelled = true)
    fun onInventoryDrag(event: InventoryDragEvent) {
        changed(event.whoClicked as? Player ?: return, event.inventory)
    }

    /**
     * [inventory] is the top inventory of the view the player is acting in. Any click while a
     * coinpurse is open counts, including a shift-click in the player's own inventory, which moves
     * coins into the coinpurse.
     */
    private fun changed(player: Player, inventory: Inventory) {
        if (inventory.holder !is CoinpurseInventoryHolder) return
        if (!scheduled.add(player.uniqueId)) return
        try {
            plugin.server.scheduler.runTaskLater(plugin, Runnable { save(player) }, DELAY_TICKS)
        } catch (e: Exception) {
            scheduled.remove(player.uniqueId)
            throw e
        }
    }

    /**
     * Saves the player's open coinpurse now, if one is open, instead of waiting out [DELAY_TICKS].
     * Called before anything else of ours saves the player's data (a mint does): that save would
     * otherwise write coins just taken out of the coinpurse into the file without their receipt,
     * and a crash before the coinpurse's own save would copy them (#332).
     */
    fun flush(player: Player) = save(player)

    private fun save(player: Player) {
        scheduled.remove(player.uniqueId)
        // A coinpurse that closed meanwhile was saved by InventoryCloseListener. That includes a
        // player who left, or left and rejoined: a rejoin gives a new Player object, whose
        // coinpurse is not this one.
        if (plugin.server.getPlayer(player.uniqueId) !== player) return
        // Whichever coinpurse is open now: if the player closed one and opened another within
        // DELAY_TICKS, clicks in the new one were batched into this save, so it must save the new
        // one. A coinpurse only ever holds its own player's balance, and it is filled only once
        // the previous one's close save has landed, so its contents are the current state.
        val open = topInventoryOf(player)?.takeIf { it.holder is CoinpurseInventoryHolder } ?: return
        // Coins held on the cursor count as still in the coinpurse: the server never writes the
        // cursor to disk, so a crash while they are held must leave them in the balance. When the
        // coinpurse closes, the cursor goes back to the inventory and the close save settles it.
        val cursor = player.itemOnCursor.takeUnless { it.type.isAir || it.amount <= 0 }
        closeListener.saveOpen(player, (open.contents.filterNotNull() + listOfNotNull(cursor)).map { it.clone() })
    }

    companion object {
        /** How long after a change the open coinpurse is saved: one second. Each save writes the whole player file on the main thread (about 7 ms measured), so a shorter delay costs more than it protects. */
        const val DELAY_TICKS = 20L
    }
}
