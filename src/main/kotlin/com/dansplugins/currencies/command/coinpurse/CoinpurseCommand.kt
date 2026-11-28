package com.dansplugins.currencies.command.coinpurse

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.coinpurse.CoinpurseInventoryHolder
import com.dansplugins.currencies.coinpurse.hasCoinpurseOpen
import com.dansplugins.currencies.command.runCommandTaskAsync
import com.dansplugins.currencies.command.runCommandTaskSync
import com.dansplugins.factionsystem.player.MfPlayerId
import org.bukkit.ChatColor.RED
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack

class CoinpurseCommand(private val plugin: Currencies) : CommandExecutor, TabCompleter {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (!sender.hasPermission("currencies.coinpurse")) {
            sender.sendMessage("${RED}You do not have permission to open your coinpurse.")
            return true
        }
        if (sender !is Player) {
            sender.sendMessage("${RED}You must be a player to open your coinpurse.")
            return true
        }
        if (!canOpenCoinpurse(sender)) return true
        val currencyService = plugin.services.currencyService
        val balanceService = plugin.services.balanceService
        plugin.runCommandTaskAsync(sender, "opening your coinpurse") {
            val balances = balanceService.getBalances(MfPlayerId.fromBukkitPlayer(sender)).mapNotNull { balance ->
                currencyService.getCurrency(balance.currencyId)?.let { currency -> currency to balance.balance }
            }
            plugin.runCommandTaskSync(sender, "opening your coinpurse") {
                // Checked again: the player may have left, or opened a coinpurse, while the balances loaded.
                if (!sender.isOnline || !canOpenCoinpurse(sender)) return@runCommandTaskSync
                val coinpurseHolder = CoinpurseInventoryHolder(plugin)
                balances.forEach { (currency, balance) ->
                    val currencyItem = currency.item
                    // A stack size below 1 (an item type that cannot stack in an inventory) would never
                    // bring the remaining balance down, and would hang the server in this loop.
                    val maxStackSize = currencyItem.type.maxStackSize.coerceAtLeast(1)
                    var remaining = balance
                    while (remaining > 0) {
                        // Each stack is added at its final size so that anything which does not fit
                        // is dropped at exactly the amount owed (#267).
                        val currencyItemStack = ItemStack(currencyItem).apply {
                            amount = minOf(remaining, maxStackSize)
                        }
                        val leftOver = coinpurseHolder.inventory.addItem(currencyItemStack)
                        if (leftOver.isNotEmpty()) {
                            leftOver.values.forEach { sender.world.dropItem(sender.location, it) }
                        }
                        remaining -= maxStackSize
                    }
                }
                sender.openInventory(coinpurseHolder.inventory)
            }
        }
        return true
    }

    /**
     * A coinpurse is filled from the stored balance, so it must not open while another is open or
     * one just closed is still being saved: the stored balance would not yet reflect the coins
     * taken out of it, and they would be handed out twice.
     */
    private fun canOpenCoinpurse(player: Player): Boolean {
        if (hasCoinpurseOpen(player)) {
            player.sendMessage("${RED}Your coinpurse is already open.")
            return false
        }
        if (plugin.coinpurseSaves.isSaving(player.uniqueId)) {
            player.sendMessage("${RED}Your coinpurse is still being saved. Try again in a moment.")
            return false
        }
        return true
    }

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        alias: String,
        args: Array<out String>
    ) = emptyList<String>()
}