package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.journal.CoinJournal
import com.dansplugins.currencies.journal.PlayerReceiptFile
import com.dansplugins.currencies.journal.Receipts
import org.bukkit.ChatColor.RED
import org.bukkit.event.player.PlayerQuitEvent
import java.util.concurrent.ConcurrentHashMap
import org.bukkit.ChatColor.GREEN
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority.LOWEST
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.plugin.IllegalPluginAccessException
import java.util.logging.Level.SEVERE

/**
 * Finishes the coin moves a crash cut off (#332). When a player joins, the receipts in their saved
 * data are set against the database's record, see [CoinJournal.reconcile]. Their coinpurse stays
 * closed until that is done, so that it cannot be filled from a balance the receipts are about to
 * correct.
 */
class CoinRecoveryListener(private val plugin: Currencies) : Listener {

    @EventHandler(priority = LOWEST)
    fun onJoin(event: PlayerJoinEvent) = recover(event.player)

    /** For a plugin enabled, or reloaded, while players are online: they never fire a join event. */
    fun recoverOnlinePlayers() {
        plugin.server.onlinePlayers.forEach(::recover)
        pruneOldRows()
    }

    /** Settled mint rows are kept for 30 days, far longer than any receipt, and then deleted. */
    private fun pruneOldRows() {
        try {
            plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
                try {
                    plugin.coinJournal.ledger.prune(System.currentTimeMillis() - CoinJournal.ROW_RETENTION_MILLIS)
                } catch (e: Exception) {
                    plugin.logger.log(java.util.logging.Level.WARNING, "Could not prune old mint records: ${e.message}", e)
                }
            })
        } catch (e: IllegalPluginAccessException) {
            // disabling
        }
    }

    /** Players whose coinpurse is held closed by a recovery that has not finished. Each entry is one hold on [CoinpurseSaves]. */
    private val holding = ConcurrentHashMap.newKeySet<Player>()

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) = release(event.player)

    /** Ends every recovery and its hold on a coinpurse. Called when the plugin disables, so that waiting for saves is not held up by retries. */
    fun shutdown() {
        holding.toList().forEach(::release)
    }

    private fun release(player: Player) {
        if (holding.remove(player)) plugin.coinpurseSaves.end(player.uniqueId)
    }

    private fun recover(player: Player) {
        // Pending mints of an earlier run need no receipt to be found, so every join asks the database.
        plugin.coinpurseSaves.begin(player.uniqueId)
        holding.add(player)
        attempt(player, 1)
    }

    /** Main thread: reads the player's receipts as they are now and checks them against the database on an async task. */
    private fun attempt(player: Player, number: Int) {
        val receipts = PlayerReceiptFile(plugin, player).read()
        try {
            plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable { reconcile(player, receipts, number) })
        } catch (e: Exception) {
            release(player)
            if (e !is IllegalPluginAccessException) throw e
        }
    }

    private fun reconcile(player: Player, receipts: Receipts, number: Int) {
        val uuid = player.uniqueId
        try {
            val report = plugin.coinJournal.reconcile(uuid.toString(), receipts)
            // A rebuilt mint raised a minted total behind the cache's back.
            report.totalsRaised.forEach { plugin.services.currencyService.refresh(CurrencyId(it)) }
            if (report.changedAnything) {
                plugin.logger.info(
                    "Finished coin moves cut off by a crash for ${player.name} ($uuid): coinpurse " +
                        (if (report.purseApplied) "restored" else "unchanged") +
                        ", ${report.mintsSettled} mints settled, ${report.mintsCredited.size} credited to the coinpurse."
                )
            }
            report.foreignOwner?.let {
                plugin.logger.warning("The coin receipts in the player data of ${player.name} ($uuid) were written for another player ($it), so they were ignored and removed. Was a player file copied?")
            }
            if (report.forget.isNotEmpty() || report.mintsCredited.isNotEmpty() || report.foreignOwner != null) afterReconcile(player, report)
            release(player)
        } catch (e: Throwable) {
            failed(player, number, e)
        }
    }

    /**
     * The database could not be asked. The coinpurse stays closed, because one filled from balances
     * the receipts are about to correct would copy coins, and the check is repeated: quickly at
     * first, then every [SLOW_RETRY_TICKS] for as long as the player is online. Nothing waits on a
     * thread between tries, and nothing else of the player's is blocked.
     */
    private fun failed(player: Player, number: Int, e: Throwable) {
        val uuid = player.uniqueId
        plugin.logger.log(
            SEVERE,
            "Could not check ${player.name} ($uuid) for coin moves cut off by a crash (try $number): ${e.message}. " +
                "Their coinpurse stays closed and the check is repeated; their receipts stay in their data.",
            e
        )
        try {
            plugin.server.scheduler.runTask(plugin, Runnable {
                if (number == QUICK_TRIES && plugin.server.getPlayer(uuid) === player) {
                    player.sendMessage("${RED}Your coinpurse is closed for now: the server could not reach its database to check it. It opens again by itself once the database answers. Your coins are safe.")
                }
                val delay = if (number < QUICK_TRIES) QUICK_RETRY_TICKS * number else SLOW_RETRY_TICKS
                plugin.server.scheduler.runTaskLater(plugin, Runnable {
                    if (!holding.contains(player)) return@Runnable
                    if (plugin.server.getPlayer(uuid) !== player) return@Runnable release(player)
                    attempt(player, number + 1)
                }, delay)
            })
        } catch (x: IllegalPluginAccessException) {
            release(player)
        }
    }

    private companion object {
        /** Tries made a moment apart before the slow pace starts. */
        const val QUICK_TRIES = 3
        const val QUICK_RETRY_TICKS = 40L
        /** Once the quick tries are used up: every 30 seconds. */
        const val SLOW_RETRY_TICKS = 600L
    }

    private fun afterReconcile(player: Player, report: CoinJournal.Report) {
        try {
            plugin.server.scheduler.runTask(plugin, Runnable {
                if (plugin.server.getPlayer(player.uniqueId) !== player) return@Runnable
                val file = PlayerReceiptFile(plugin, player)
                if (report.foreignOwner != null) file.write(Receipts())
                else if (report.forget.isNotEmpty()) file.write(file.read().withoutMints { it.id in report.forget })
                report.mintsCredited.forEach { mint ->
                    val name = plugin.services.currencyService.getCurrency(CurrencyId(mint.currencyId))?.name ?: mint.currencyId
                    player.sendMessage("${GREEN}A mint cut off by a crash was finished: ${mint.amount} x $name were added to your coinpurse.")
                }
            })
        } catch (e: IllegalPluginAccessException) {
            // The plugin is disabling; the receipts are looked at again at the next join.
        }
    }
}
