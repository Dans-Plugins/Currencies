package com.dansplugins.currencies.command.currency.mint

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.config.CurrenciesConfig
import com.dansplugins.currencies.command.unquoteSafely
import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.currency.CurrencyStatus.ACTIVE
import com.dansplugins.currencies.currency.CurrencyUpdateRefusedException
import com.dansplugins.currencies.journal.CoinLedger
import com.dansplugins.currencies.journal.PlayerDataSaveException
import com.dansplugins.currencies.journal.PlayerReceiptFile
import com.dansplugins.factionsystem.failure.ServiceFailureType.CONFLICT
import com.dansplugins.factionsystem.failure.ServiceFailureType.NOT_FOUND
import com.dansplugins.currencies.permission.MfCopies
import com.dansplugins.factionsystem.player.MfPlayer
import com.dansplugins.factionsystem.player.MfPlayerId
import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dev.forkhandles.result4k.onFailure
import org.bukkit.ChatColor.GREEN
import org.bukkit.ChatColor.RED
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.IllegalPluginAccessException
import java.util.UUID
import java.util.logging.Level.SEVERE

class CurrencyMintCommand(private val plugin: Currencies) : CommandExecutor, TabCompleter {
    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (!sender.hasPermission("currencies.mint")) {
            sender.sendMessage("${RED}You do not have permission to mint currencies.")
            return true
        }
        if (sender !is Player) {
            sender.sendMessage("${RED}You must be a player to mint currencies.")
            return true
        }
        if (args.isEmpty()) {
            sender.sendMessage("${RED}Usage: /currency mint [currency] (amount)")
            return true
        }
        val unquotedArgs = args.unquoteSafely()
        val powerCostEnabled = plugin.config.getBoolean("currencies.powerCostEnabled")
        val powerCost = CurrenciesConfig.powerCost(plugin.config)
        val itemCostEnabled = plugin.config.getBoolean("currencies.itemCostEnabled")
        plugin.server.scheduler.runTaskAsynchronously(plugin, guardedTask(sender) Runnable@{
            val parsedAmount = if (unquotedArgs.size > 1) unquotedArgs.last().toIntOrNull() else null
            val lastArgOffset = if (parsedAmount == null) 0 else 1
            val amount = parsedAmount ?: 1
            // A zero or negative amount would credit power back and lower the minted total (#225).
            if (amount < 1) {
                sender.sendMessage("${RED}The amount must be at least 1.")
                return@Runnable
            }
            // Coins beyond a full inventory are dropped as item entities: a huge amount with no
            // item cost would flood the world with them, and could overflow the minted total.
            if (amount > MAX_MINT_AMOUNT) {
                sender.sendMessage("${RED}At most $MAX_MINT_AMOUNT coins can be minted at once.")
                return@Runnable
            }
            val currencyService = plugin.services.currencyService
            val currency = currencyService.getCurrency(CurrencyId(unquotedArgs[0]))
                ?: currencyService.getCurrency(unquotedArgs.dropLast(lastArgOffset).joinToString(" "))
            if (currency == null) {
                val sharingName = currencyService.getCurrenciesByName(unquotedArgs.dropLast(lastArgOffset).joinToString(" "))
                if (sharingName.size > 1) {
                    // getCurrency(name) finds nothing when several currencies share the name.
                    sender.sendMessage("${RED}More than one currency has that name. Use the currency's ID instead: ${sharingName.joinToString { it.id.value }}")
                } else {
                    sender.sendMessage("${RED}There is no currency by that name.")
                }
                return@Runnable
            }
            if (currency.status != ACTIVE) {
                sender.sendMessage("${RED}That currency is no longer active.")
                return@Runnable
            }
            val playerId = MfPlayerId.fromBukkitPlayer(sender)
            val playerService = plugin.medievalFactions.services.playerService
            val mfPlayer = playerService.getPlayer(playerId) ?: playerService.save(MfPlayer(plugin.medievalFactions, sender)).onFailure {
                sender.sendMessage("${RED}Failed to save player information.")
                plugin.logger.log(SEVERE, "Failed to save player: ${it.reason.message}", it.reason.cause)
                return@Runnable
            }
            val factionService = plugin.medievalFactions.services.factionService
            val playerFaction = factionService.getFaction(playerId)
            val role = playerFaction?.getRole(playerId)
            if (playerFaction?.id != currency.factionId || role == null || !role.hasPermission(playerFaction, plugin.factionPermissions.mintCurrency(currency.id))) {
                sender.sendMessage("${RED}Your role in this faction does not give you permission to mint this currency.")
                return@Runnable
            }
            if (powerCostEnabled) {
                val powerRequired = amount * powerCost
                if (mfPlayer.power < powerRequired) {
                    sender.sendMessage("${RED}You need at least $powerRequired power to mint $amount ${currency.name}")
                    return@Runnable
                }
            }
            plugin.server.scheduler.runTask(plugin, guardedTask(sender) syncTask@{
                // A player who left while the checks above ran has had their data saved already:
                // items taken from them now would not stick, so nothing is taken or recorded.
                if (!sender.isOnline) return@syncTask
                if (itemCostEnabled) {
                    if (!sender.inventory.containsAtLeast(ItemStack(currency.item.type), amount)) {
                        sender.sendMessage("${RED}You need at least $amount x ${currency.item.type.toString().lowercase().replace('_', ' ')} to mint $amount ${currency.name}")
                        return@syncTask
                    }
                    // Taken before anything is saved so that the items cannot be spent elsewhere
                    // while the saves run. They are handed back if either save fails (#296).
                    sender.inventory.removeItem(ItemStack(currency.item.type, amount))
                }
                // Counted as in flight from here, so a disable waits for the saves below rather than
                // closing the connection pool under them.
                plugin.mintsInFlight.begin()
                // Names this mint in the database and, once the coins are given, in the player's saved data.
                val opId = UUID.randomUUID()
                plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
                    // Anything thrown here (such as a NoSuchMethodError from a Medieval Factions API
                    // change) counts as a failed mint, so that the items taken above are handed back.
                    val recorded = try {
                        recordMint(sender, mfPlayer, currency, amount, powerCostEnabled, powerCost, opId)
                    } catch (e: Throwable) {
                        plugin.logger.log(SEVERE, "Failed to mint $amount ${currency.name}: $e", e)
                        sender.sendMessage("${RED}Something went wrong, so nothing was minted. Please tell a server administrator.")
                        false
                    } finally {
                        plugin.mintsInFlight.end()
                    }
                    try {
                        plugin.server.scheduler.runTask(plugin, Runnable {
                            // Checked here, immediately before the inventory is changed: a player who
                            // left after the items were taken has had their data saved, and anything
                            // put into the stale Player object would be lost.
                            val recipient = onlinePlayer(sender)
                            // Coins are only given once the cost and the minted total have both been saved (#296).
                            if (recorded) {
                                if (recipient != null) {
                                    recipient.giveOrDrop(ItemStack(currency.item), amount)
                                    recipient.sendMessage("${GREEN}Minted $amount x ${currency.name}.")
                                    // In this same step, so that no save of the player's data can hold the
                                    // coins without the receipt: after a crash the receipt is what tells
                                    // the next join that the coins were saved (#332).
                                    recordCoinsGiven(recipient, currency, amount, opId)
                                } else {
                                    creditToCoinpurse(sender, currency, amount, opId)
                                }
                            } else if (itemCostEnabled) {
                                if (recipient != null) {
                                    recipient.giveOrDrop(ItemStack(currency.item.type), amount)
                                } else {
                                    // The mint failed and the player has gone: the raw items cannot be
                                    // put back into saved player data, so they are dropped where the
                                    // player was and logged for staff.
                                    plugin.logger.severe(
                                        "${sender.name} (${sender.uniqueId}) left before the item cost of a failed mint could be handed back; " +
                                            "$amount x ${currency.item.type} were dropped at their last location ${sender.location}"
                                    )
                                    sender.dropAt(ItemStack(currency.item.type), amount, sender.location)
                                }
                            }
                        })
                    } catch (e: IllegalPluginAccessException) {
                        // The plugin was disabled while the mint was saved, so nothing can be handed
                        // over any more. Logged with what was owed, so staff can make it good.
                        val owed = if (recorded) "$amount x ${currency.name} (minted and recorded as $opId; added to their coinpurse at their next join)"
                            else if (itemCostEnabled) "$amount x ${currency.item.type} (the item cost of a failed mint)"
                            else null
                        if (owed != null) {
                            plugin.logger.log(SEVERE, "Could not give ${sender.name} (${sender.uniqueId}) $owed: the plugin was disabled first", e)
                        }
                    }
                })
            })
        })
        return true
    }

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        alias: String,
        args: Array<out String>
    ) = when {
        args.isEmpty() -> plugin.services.currencyService.currencies.map(Currency::name)
        args.size == 1 -> plugin.services.currencyService.currencies.map(Currency::name).filter { it.lowercase().startsWith(args[0].lowercase()) }
        else -> emptyList()
    }

    /**
     * Saves the power cost and then the minted total, refunding the power when the minted total
     * cannot be saved. Returns whether both were saved; when not, the sender has been told why.
     */
    private fun recordMint(
        sender: Player,
        snapshot: MfPlayer,
        currency: Currency,
        amount: Int,
        powerCostEnabled: Boolean,
        powerCost: Double,
        opId: UUID
    ): Boolean {
        val powerRequired = amount * powerCost
        if (powerCostEnabled) {
            val playerService = plugin.medievalFactions.services.playerService
            // Re-read so that the cost is taken from the player's current power rather than the snapshot checked earlier.
            val current = playerService.getPlayer(snapshot.id) ?: snapshot
            if (current.power < powerRequired) {
                sender.sendMessage("${RED}You need at least $powerRequired power to mint $amount ${currency.name}")
                return false
            }
            when (val result = playerService.save(MfCopies.player(current, current.power - powerRequired))) {
                is Success -> Unit
                is Failure -> {
                    sender.sendMessage("${RED}Failed to save player information.")
                    plugin.logger.log(SEVERE, "Failed to save player: ${result.reason.message}", result.reason.cause)
                    return false
                }
            }
        }
        if (saveMintedTotal(sender, currency.id, amount, opId)) return true
        if (powerCostEnabled) refundPower(snapshot, powerRequired)
        return false
    }

    /**
     * Adds [amount] to the currency's minted total and records the mint as [opId], in one database
     * transaction ([com.dansplugins.currencies.currency.CurrencyService.reserveMint]), so that a
     * crash can never leave coins counted that no record accounts for: a restart either finds the
     * coins' receipt in the player's saved data or puts the coins in their coinpurse (#332). A
     * mint is an addition in the database, so a rename, description change or other mint saved at
     * the same moment neither refuses it nor is overwritten by it (#296).
     */
    private fun saveMintedTotal(sender: Player, currencyId: CurrencyId, amount: Int, opId: UUID): Boolean {
        val reservation = try {
            plugin.services.currencyService.reserveMint(currencyId, opId, sender.uniqueId.toString(), amount)
        } catch (e: Exception) {
            sender.sendMessage("${RED}Failed to save currency.")
            plugin.logger.log(SEVERE, "Failed to save currency: ${e.message}", e)
            return false
        }
        when (reservation) {
            CoinLedger.Reservation.RESERVED -> return true
            CoinLedger.Reservation.OVERFLOW ->
                sender.sendMessage("${RED}No more of this currency can be minted: its minted total would exceed ${Int.MAX_VALUE}.")
            CoinLedger.Reservation.INACTIVE, CoinLedger.Reservation.NOT_FOUND ->
                sender.sendMessage("${RED}That currency is no longer active.")
        }
        return false
    }

    /**
     * Main thread, in the step that gave the coins: records them in the player's saved data and
     * saves it, then settles the mint in the database on an async task.
     */
    private fun recordCoinsGiven(recipient: Player, currency: Currency, amount: Int, opId: UUID) {
        try {
            // If the coinpurse is open, its contents are recorded first: the save below writes the
            // inventory, and coins just taken out of the coinpurse must not reach the file without
            // their receipt.
            plugin.coinpurseSync?.flush(recipient)
            plugin.coinJournal.stageMint(PlayerReceiptFile(plugin, recipient), opId, currency.id.value, amount)
        } catch (e: PlayerDataSaveException) {
            // The receipt is in memory and the coins are given, but the file is not on disk. The mint
            // stays PENDING on purpose: a crash before the next successful save leaves neither the
            // coins nor the receipt in the file, and the next join adds the coins to the coinpurse;
            // a later successful save holds both, and the next join settles the mint from the receipt.
            plugin.logger.log(SEVERE, "The player data of ${recipient.name} could not be saved after minting $opId; the mint stays pending: ${e.message}", e)
            return
        } catch (e: Exception) {
            // The coins are given but no receipt could be recorded. The mint is settled anyway, so that a
            // restart cannot give the same coins a second time; the cost is that a crash before the
            // player's next save would lose them, which is logged for the staff.
            plugin.logger.log(
                SEVERE,
                "Minted $amount x ${currency.name} for ${recipient.name} (${recipient.uniqueId}) but could not record the receipt of mint $opId; " +
                    "the mint is settled without one: ${e.message}",
                e
            )
            settleMint(opId)
            return
        }
        settleMint(opId)
    }

    private fun settleMint(opId: UUID) {
        plugin.mintsInFlight.begin()
        try {
            plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
                try {
                    plugin.coinJournal.finishMint(opId)
                } catch (e: Exception) {
                    plugin.logger.log(SEVERE, "Failed to settle mint $opId: ${e.message}. The receipt in the player's data settles it at their next join.", e)
                } finally {
                    plugin.mintsInFlight.end()
                }
            })
        } catch (e: Exception) {
            plugin.mintsInFlight.end()
        }
    }

    /** [player] if still online, else the same player's new Player object if they have rejoined, else null. */
    private fun onlinePlayer(player: Player): Player? =
        if (player.isOnline) player else plugin.server.getPlayer(player.uniqueId)?.takeIf { it.isOnline }

    /**
     * Hands minted coins to a player who left after the mint was recorded, by adding them to the
     * player's coinpurse balance, which is stored rather than held in player data. The coinpurse is
     * marked as saving first (on the main thread), so it cannot be opened, and filled from the old
     * balance, until the coins are added. A coinpurse save already pending from the player's
     * disconnect is waited for, so its total cannot overwrite the coins added here.
     */
    private fun creditToCoinpurse(player: Player, currency: Currency, amount: Int, opId: UUID) {
        val playerUuid = player.uniqueId
        plugin.coinpurseSaves.begin(playerUuid)
        val owed = "$amount x ${currency.name} (${currency.id.value}) minted by ${player.name} ($playerUuid), who left before they could be given"
        try {
            plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
                try {
                    plugin.coinpurseSaves.awaitOthers(playerUuid, COINPURSE_WAIT_MILLIS)
                    if (plugin.coinJournal.ledger.creditMintToPurse(opId)) {
                        plugin.logger.info("Added $owed to their coinpurse.")
                    } else {
                        plugin.logger.severe("Could not add $owed to their coinpurse; they are owed these coins.")
                    }
                } catch (e: Exception) {
                    plugin.logger.log(SEVERE, "Could not add $owed to their coinpurse; they are owed these coins: ${e.message}", e)
                } finally {
                    plugin.coinpurseSaves.end(playerUuid)
                }
            })
        } catch (e: Exception) {
            plugin.coinpurseSaves.end(playerUuid)
            plugin.logger.log(SEVERE, "Could not add $owed to their coinpurse; they are owed these coins: ${e.message}", e)
        }
    }

    private fun refundPower(snapshot: MfPlayer, powerRequired: Double) {
        val playerService = plugin.medievalFactions.services.playerService
        val current = playerService.getPlayer(snapshot.id) ?: snapshot
        val result = playerService.save(MfCopies.player(current, current.power + powerRequired))
        if (result is Failure) {
            plugin.logger.log(SEVERE, "Failed to refund $powerRequired power to ${snapshot.name} after a failed mint: ${result.reason.message}", result.reason.cause)
        }
    }

    /**
     * A task that reports anything thrown by [block] to the log and tells [sender], rather than
     * leaving only an unexplained task exception in the console.
     */
    private fun guardedTask(sender: Player, block: () -> Unit) = Runnable {
        try {
            block()
        } catch (e: Throwable) {
            plugin.logger.log(SEVERE, "Failed to run /currency mint: $e", e)
            sender.sendMessage("${RED}Something went wrong, so nothing was minted. Please tell a server administrator.")
        }
    }

    /**
     * Gives [amount] of [item] in stacks no larger than the item allows, dropping what does not
     * fit, so no oversized stack is ever created in the inventory or in the world.
     */
    private fun Player.dropAt(item: ItemStack, amount: Int, location: org.bukkit.Location) {
        val maxStackSize = item.type.maxStackSize.coerceAtLeast(1)
        var remaining = amount
        while (remaining > 0) {
            val stackSize = minOf(remaining, maxStackSize)
            location.world?.dropItem(location, item.clone().apply { this.amount = stackSize })
            remaining -= stackSize
        }
    }

    private fun Player.giveOrDrop(item: ItemStack, amount: Int) {
        val maxStackSize = item.type.maxStackSize.coerceAtLeast(1)
        var remaining = amount
        while (remaining > 0) {
            val stackSize = minOf(remaining, maxStackSize)
            inventory.addItem(item.clone().apply { this.amount = stackSize }).values.forEach { world.dropItem(location, it) }
            remaining -= stackSize
        }
    }

    companion object {
        /** The most coins one `/currency mint` may make: a full inventory of 64-stacks. */
        const val MAX_MINT_AMOUNT = 36 * 64
        private const val COINPURSE_WAIT_MILLIS = 10_000L
    }
}
