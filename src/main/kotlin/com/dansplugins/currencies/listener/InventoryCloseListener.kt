package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.balance.Balance
import com.dansplugins.currencies.coinpurse.CoinpurseInventoryHolder
import com.dansplugins.currencies.item.currencyOf
import com.dansplugins.factionsystem.player.MfPlayerId
import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.factionsystem.failure.ServiceFailure
import com.dansplugins.factionsystem.failure.ServiceFailureType.CONFLICT
import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import org.bukkit.ChatColor.RED
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.inventory.ItemStack
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level.SEVERE
import java.util.logging.Level.WARNING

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
     * Saves [items], a snapshot of [player]'s still open coinpurse, as their balances on an async
     * task, then writes their player data. This keeps the stored balance in step with the coinpurse
     * while it is open, so that coins taken out of it are not also still in the stored balance if
     * the server saves the player's inventory and then crashes before the coinpurse closes. Nothing
     * is dropped: the coinpurse is still open.
     */
    fun saveOpen(player: Player, items: List<ItemStack>) {
        saveAsync(player, items, SaveKind.OPEN)
    }

    private fun saveAsync(player: Player, items: List<ItemStack>, kind: SaveKind) {
        val playerUuid = player.uniqueId
        plugin.coinpurseSaves.begin(playerUuid)
        val ticket = plugin.coinpurseSaves.ticket()
        try {
            plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
                saveCoinpurse(player, items, ticket, kind, dropOnMainThread = true)
                savePlayerData(player)
            })
        } catch (e: Exception) {
            plugin.coinpurseSaves.end(playerUuid)
            throw e
        }
    }

    /**
     * Saves [items], the contents of [player]'s coinpurse, as their balances on the calling thread,
     * dropping anything that is not a coin at the player's feet. Used while the plugin disables,
     * when no task can be scheduled and this listener no longer receives events.
     */
    fun saveNow(player: Player, items: List<ItemStack>) {
        plugin.coinpurseSaves.begin(player.uniqueId)
        val ticket = plugin.coinpurseSaves.ticket()
        saveCoinpurse(player, items, ticket, SaveKind.CLOSE, dropOnMainThread = false)
    }

    /**
     * Writes the player's data (inventory included) to disk right after the coinpurse's balances
     * are committed. The two live in different stores: the balance in the database at once, the
     * inventory only when the server next saves player data. A crash in between used to give back
     * coins just put into the coinpurse, since the stale inventory still held them. This narrows
     * that window to the moment between the two writes. It always writes the inventory as it is
     * now, never an older copy, so it cannot overwrite newer data.
     */
    private fun savePlayerData(player: Player) {
        try {
            plugin.server.scheduler.runTask(plugin, Runnable {
                // A player who left was saved on quit. One who left and rejoined has a new Player
                // object; saving the old one would write its stale inventory.
                if (plugin.server.getPlayer(player.uniqueId) !== player) return@Runnable
                try {
                    player.saveData()
                } catch (e: Exception) {
                    plugin.logger.log(WARNING, "Failed to save the player data of ${player.name} after their coinpurse closed: ${e.message}", e)
                }
            })
        } catch (e: Exception) {
            // The plugin was disabled meanwhile; the server saves player data as it stops.
        }
    }

    private fun saveCoinpurse(player: Player, items: List<ItemStack>, ticket: Long, kind: SaveKind, dropOnMainThread: Boolean) {
        try {
            val wrote = plugin.coinpurseSaves.writeIfNewest(player.uniqueId, ticket) {
                writeCoinpurse(player, items, kind, dropOnMainThread)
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

    private fun writeCoinpurse(player: Player, items: List<ItemStack>, kind: SaveKind, dropOnMainThread: Boolean) {
        try {
            val currencyService = plugin.services.currencyService
            val balanceService = plugin.services.balanceService
            val currencies = currencyService.currencies
            val itemsByCurrency = items.groupBy { item -> currencies.currencyOf(item) }
            val newBalances = itemsByCurrency.mapValues { (_, items) ->
                items.sumOf { it.amount }
            }
            itemsByCurrency[null]?.takeIf { kind == SaveKind.CLOSE }?.let { notCoins ->
                val drop = Runnable { notCoins.forEach { player.world.dropItem(player.location, it) } }
                if (dropOnMainThread) plugin.server.scheduler.runTask(plugin, drop) else drop.run()
            }
            val playerId = MfPlayerId.fromBukkitPlayer(player)
            currencies.forEach { currency ->
                val newBalance = newBalances[currency] ?: 0
                try {
                    val failure = saveBalance(playerId, currency.id, newBalance) ?: return@forEach
                    tellFailure(player, kind, "Failed to save balance for ${currency.name}: ${failure.message}")
                    plugin.logger.log(SEVERE, "Failed to save balance: ${failure.message}. ${lostCoins(player, currency, newBalance)}", failure.cause)
                } catch (e: Exception) {
                    // One currency failing must not stop the others being saved.
                    tellFailure(player, kind, "Failed to save balance for ${currency.name}: ${e.message}")
                    plugin.logger.log(SEVERE, "Failed to save balance for ${currency.name} (${player.name}): ${e.message}. ${lostCoins(player, currency, newBalance)}", e)
                }
            }
        } catch (e: Exception) {
            tellFailure(player, kind, "Failed to save your coinpurse. The error has been logged for the server staff.")
            plugin.logger.log(SEVERE, "Failed to save the coinpurse of ${player.name}: ${e.message}", e)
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

    /**
     * Stores [newBalance], the coinpurse's whole content of one currency, as the player's balance.
     * It is a total rather than a change, so on a version conflict (a write that landed since the
     * balance was read) it is simply written again over the latest version, up to
     * [MAX_SAVE_ATTEMPTS] times, instead of the coins in the coinpurse being lost. Returns the last
     * failure, or null once saved.
     */
    private fun saveBalance(playerId: MfPlayerId, currencyId: CurrencyId, newBalance: Int): ServiceFailure? {
        val balanceService = plugin.services.balanceService
        var failure: ServiceFailure? = null
        repeat(MAX_SAVE_ATTEMPTS) {
            val balance = balanceService.getBalance(playerId, currencyId)
                ?.copy(balance = newBalance)
                ?: Balance(playerId, currencyId, balance = newBalance)
            when (val result = balanceService.save(balance)) {
                is Success -> return null
                is Failure -> {
                    failure = result.reason
                    if (result.reason.type != CONFLICT) return result.reason
                }
            }
        }
        return failure
    }

    /** What a failed save cost the player, logged so that staff can restore it by hand. */
    private fun lostCoins(player: Player, currency: Currency, newBalance: Int) =
        "The coinpurse of ${player.name} (${player.uniqueId}) held $newBalance ${currency.name} (${currency.id.value}), " +
            "which were not saved; the stored balance is unchanged"

    private companion object {
        const val MAX_SAVE_ATTEMPTS = 3
    }

}
