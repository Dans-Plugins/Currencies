package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.coinpurse.CoinpurseInventoryHolder
import com.dansplugins.currencies.item.currencyOf
import com.dansplugins.currencies.journal.PlayerDataSaveException
import com.dansplugins.currencies.journal.PlayerReceiptFile
import com.dansplugins.currencies.journal.PurseReceipt
import org.bukkit.ChatColor.RED
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.inventory.ItemStack
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level.SEVERE

class InventoryCloseListener(private val plugin: Currencies) : Listener {

    /** Why a coinpurse is saved: it closed, or it is still open and was changed. */
    private enum class SaveKind { CLOSE, OPEN }

    /** Players already told that a save of their open coinpurse failed. Cleared when it closes. */
    private val openSaveFailureNotified = ConcurrentHashMap.newKeySet<UUID>()

    @EventHandler
    fun onInventoryClose(event: InventoryCloseEvent) {
        val holder = event.inventory.holder
        if (holder !is CoinpurseInventoryHolder) return
        val player = event.player
        if (player !is Player) return
        // Copied here on the main thread, so the async save never reads a live inventory's stacks.
        val items = event.inventory.contents.filterNotNull().map { it.clone() }
        if (!plugin.isEnabled) {
            // Bukkit skips a disabled plugin's handlers, so this is not normally reached while the
            // plugin disables: Currencies.onDisable saves open coinpurses through saveNow instead.
            saveNow(player, items)
            return
        }
        openSaveFailureNotified.remove(player.uniqueId)
        saveAsync(player, items, SaveKind.CLOSE)
    }

    /**
     * Saves [items], a snapshot of [player]'s still open coinpurse, without dropping anything: the
     * coinpurse is still open. This keeps the stored balance in step with the coinpurse while it
     * is open, so that coins taken out of it are not also still in the stored balance if the
     * server saves the player's inventory and then crashes before the coinpurse closes.
     */
    fun saveOpen(player: Player, items: List<ItemStack>) {
        saveAsync(player, items, SaveKind.OPEN)
    }

    /**
     * What a coinpurse save does, and in which order (#332). On the main thread, in one step: the
     * coinpurse's contents are recorded as a receipt in the player's data and the data is saved
     * ([CoinJournal.stagePurse]). Only then does an async task write the balances
     * ([CoinJournal.commitPurse]). So the saved inventory and the stored balance never disagree
     * after a crash: either the file has the receipt, and the next join writes the balances it
     * says, or it does not, and the inventory in it is the one the old balances belong to.
     */
    private fun saveAsync(player: Player, items: List<ItemStack>, kind: SaveKind) {
        val playerUuid = player.uniqueId
        plugin.coinpurseSaves.begin(playerUuid)
        val ticket = plugin.coinpurseSaves.ticket()
        val receipt = try {
            stage(player, items, kind)
        } catch (e: PlayerDataSaveException) {
            // The player's data did not reach the disk. The database is left as it is, which is what
            // the disk still agrees with, and the save is tried again until it works (see retrySave).
            saveFailed(player, kind, ticket, e)
            return
        } catch (e: Exception) {
            finishFailed(player, kind, e)
            return
        }
        try {
            plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
                commit(player, receipt, ticket, kind)
            })
        } catch (e: Exception) {
            plugin.coinpurseSaves.end(playerUuid)
            throw e
        }
    }

    /** Players whose data could not be saved and whose coinpurse stays closed until it can. */
    private val retrying = ConcurrentHashMap.newKeySet<UUID>()

    /**
     * The player file could not be written, so the database is not updated: after a crash both would
     * then show the older state, which agrees. The receipt is already in the player's memory. The
     * coinpurse stays closed (it would be filled from the older balances) and the save is repeated
     * every [RETRY_TICKS] until it works, the player leaves, or the plugin disables.
     */
    private fun saveFailed(player: Player, kind: SaveKind, ticket: Long, e: PlayerDataSaveException) {
        plugin.logger.log(SEVERE, "${e.message}. The coinpurse of ${player.name} (${player.uniqueId}) stays closed and the save is retried; the database was not changed.", e)
        if (!retrying.add(player.uniqueId)) {
            // A retry is already running and will store the newest receipt: this save's hold ends here.
            plugin.coinpurseSaves.end(player.uniqueId)
            return
        }
        tellFailure(player, kind, "The server could not save your player data, so your coinpurse is closed for now. It opens again once saving works. Nothing is lost.")
        scheduleRetry(player, ticket)
    }

    private fun scheduleRetry(player: Player, ticket: Long) {
        try {
            plugin.server.scheduler.runTaskLater(plugin, Runnable { retrySave(player, ticket) }, RETRY_TICKS)
        } catch (e: Exception) {
            giveUpRetry(player)
        }
    }

    private fun retrySave(player: Player, ticket: Long) {
        val uuid = player.uniqueId
        if (!retrying.contains(uuid)) return // shut down meanwhile
        if (plugin.server.getPlayer(uuid) !== player) return giveUpRetry(player)
        val file = PlayerReceiptFile(plugin, player)
        val receipts = try {
            file.saveData()
            file.read()
        } catch (e: PlayerDataSaveException) {
            plugin.logger.warning("Saving the player data of ${player.name} still fails: ${e.message}")
            return scheduleRetry(player, ticket)
        }
        retrying.remove(uuid)
        val receipt = receipts.purse ?: return plugin.coinpurseSaves.end(uuid)
        plugin.logger.info("Saving the player data of ${player.name} works again; their coinpurse is stored now.")
        try {
            plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable { commit(player, receipt, ticket, SaveKind.CLOSE) })
        } catch (e: Exception) {
            plugin.coinpurseSaves.end(uuid)
        }
    }

    private fun giveUpRetry(player: Player) {
        if (retrying.remove(player.uniqueId)) plugin.coinpurseSaves.end(player.uniqueId)
    }

    /** Stops every retry, ending the holds they keep on coinpurses. Called when the plugin disables. */
    fun shutdown() {
        retrying.toList().forEach { uuid ->
            if (retrying.remove(uuid)) plugin.coinpurseSaves.end(uuid)
        }
    }

    /**
     * Saves [items], the contents of [player]'s coinpurse, on the calling thread, dropping anything
     * that is not a coin at the player's feet. Used while the plugin disables, when no task can be
     * scheduled and this listener no longer receives events.
     */
    fun saveNow(player: Player, items: List<ItemStack>) {
        plugin.coinpurseSaves.begin(player.uniqueId)
        val ticket = plugin.coinpurseSaves.ticket()
        val receipt = try {
            stage(player, items, SaveKind.CLOSE)
        } catch (e: Exception) {
            finishFailed(player, SaveKind.CLOSE, e)
            return
        }
        commit(player, receipt, ticket, SaveKind.CLOSE)
    }

    private fun finishFailed(player: Player, kind: SaveKind, e: Exception) {
        try {
            tellFailure(player, kind, "Failed to save your coinpurse. The error has been logged for the server staff.")
            plugin.logger.log(SEVERE, "Failed to save the coinpurse of ${player.name}: ${e.message}", e)
        } finally {
            plugin.coinpurseSaves.end(player.uniqueId)
        }
    }

    /** Main thread: works out the totals, drops what is not a coin, and records and saves the receipt. */
    private fun stage(player: Player, items: List<ItemStack>, kind: SaveKind): PurseReceipt {
        val currencies = plugin.services.currencyService.currencies
        val itemsByCurrency = items.groupBy { item -> currencies.currencyOf(item) }
        val totals = currencies.associate { currency ->
            currency.id.value to (itemsByCurrency[currency]?.sumOf { it.amount } ?: 0)
        }
        itemsByCurrency[null]?.takeIf { kind == SaveKind.CLOSE }?.forEach { player.world.dropItem(player.location, it) }
        return plugin.coinJournal.stagePurse(PlayerReceiptFile(plugin, player), totals)
    }

    /** Async (or in place while disabling): brings the stored balances up to the receipt. */
    private fun commit(player: Player, receipt: PurseReceipt, ticket: Long, kind: SaveKind) {
        try {
            val wrote = plugin.coinpurseSaves.writeIfNewest(player.uniqueId, ticket) {
                writeCoinpurse(player, receipt, kind)
            }
            if (!wrote) {
                // A newer snapshot was saved first, so this older one would put back a stale total.
                plugin.logger.fine("Skipped an older coinpurse snapshot of ${player.name}")
            }
        } finally {
            // Saves of one player run in turn, so an open save that failed while this close save
            // waited has set its marker by now: clearing it here, too, leaves none behind.
            if (kind == SaveKind.CLOSE) openSaveFailureNotified.remove(player.uniqueId)
            plugin.coinpurseSaves.end(player.uniqueId)
        }
    }

    private fun writeCoinpurse(player: Player, receipt: PurseReceipt, kind: SaveKind) {
        try {
            if (!plugin.coinJournal.commitPurse(player.uniqueId.toString(), receipt)) {
                plugin.logger.warning(
                    "The coinpurse save of ${player.name} (${player.uniqueId}) was not stored: the database already holds a " +
                        "newer save number than ${receipt.seq}. Its contents are in the player's saved data: ${receipt.totals}"
                )
            }
        } catch (e: Exception) {
            // The receipt is in the player's data, so the next join writes these totals: nothing is lost.
            tellFailure(player, kind, "Failed to save your coinpurse: ${e.message}")
            plugin.logger.log(
                SEVERE,
                "Failed to save the coinpurse of ${player.name} (${player.uniqueId}): ${e.message}. " +
                    "Its contents are in the player's saved data and are stored at their next join: ${receipt.totals}",
                e
            )
        }
    }

    /**
     * Tells [player] a save failed. A save of the open coinpurse runs about once a second while it
     * is changed, so it tells the player once per open coinpurse (the failure is logged every
     * time); a save at close always tells them.
     */
    private fun tellFailure(player: Player, kind: SaveKind, message: String) {
        if (kind == SaveKind.OPEN && !openSaveFailureNotified.add(player.uniqueId)) return
        player.sendMessage("$RED$message")
    }


    private companion object {
        /** How often a save that failed is tried again: five seconds. */
        const val RETRY_TICKS = 100L
    }
}
