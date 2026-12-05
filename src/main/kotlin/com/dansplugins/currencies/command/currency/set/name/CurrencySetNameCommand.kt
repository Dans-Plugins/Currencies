package com.dansplugins.currencies.command.currency.set.name

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.command.LeadingCurrencyLookup
import com.dansplugins.currencies.command.NO_SUCH_CURRENCY_MESSAGE
import com.dansplugins.currencies.command.isFirstArgQuoted
import com.dansplugins.currencies.command.lookUpLeadingCurrency
import com.dansplugins.currencies.command.runCommandTaskAsync
import com.dansplugins.currencies.command.runCommandTaskSync
import com.dansplugins.currencies.command.unquoteSafely
import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.item.renamedCoinItem
import com.dansplugins.currencies.listener.CoinNameRefreshListener
import com.dansplugins.factionsystem.player.MfPlayerId
import com.dansplugins.factionsystem.failure.ServiceFailureType.CONFLICT
import dev.forkhandles.result4k.onFailure
import org.bukkit.ChatColor.GREEN
import org.bukkit.ChatColor.RED
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.conversations.ConversationContext
import org.bukkit.conversations.ConversationFactory
import org.bukkit.conversations.Prompt
import org.bukkit.conversations.StringPrompt
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import java.util.logging.Level

class CurrencySetNameCommand(private val plugin: Currencies) : CommandExecutor, TabCompleter {
    private val conversationFactory = ConversationFactory(plugin)
        .withModality(true)
        .withFirstPrompt(NamePrompt())
        .withEscapeSequence("cancel")
        .withLocalEcho(false)
        .thatExcludesNonPlayersWithMessage("${RED}You must be a player to rename currencies.")
        .addConversationAbandonedListener { event ->
            if (!event.gracefulExit()) {
                val conversable = event.context.forWhom
                if (conversable is Player) {
                    conversable.sendMessage("${RED}Operation cancelled.")
                }
            }
        }

    private inner class NamePrompt : StringPrompt() {
        override fun getPromptText(context: ConversationContext): String = "Enter the new name of the currency, or type 'cancel' to cancel."
        override fun acceptInput(context: ConversationContext, input: String?): Prompt? {
            val conversable = context.forWhom
            if (conversable !is Player) return END_OF_CONVERSATION
            if (input == null) return END_OF_CONVERSATION
            val currencyId = context.getSessionData("currency") as? String ?: return END_OF_CONVERSATION
            setCurrencyName(conversable, CurrencyId(currencyId), input)
            return END_OF_CONVERSATION
        }
    }

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (!sender.hasPermission("currencies.rename")) {
            sender.sendMessage("${RED}You do not have permission to rename currencies.")
            return true
        }
        if (sender !is Player) {
            sender.sendMessage("${RED}You must be a player to rename currencies.")
            return true
        }
        val unquotedArgs = args.unquoteSafely()
        if (unquotedArgs.isEmpty()) {
            sender.sendMessage("${RED}Usage: /currency set name [currency name] (new currency name)")
            return true
        }
        // The currency cache is in memory, so it is safe to read here on the main thread.
        val currencyService = plugin.services.currencyService
        val (currency, rest) = when (val lookup = currencyService.lookUpLeadingCurrency(unquotedArgs, isFirstArgQuoted(args, unquotedArgs))) {
            is LeadingCurrencyLookup.Found -> lookup.currency to lookup.rest
            is LeadingCurrencyLookup.Failed -> {
                sender.sendMessage(lookup.lookup.message)
                return true
            }
        }
        if (rest.isEmpty()) {
            val conversation = conversationFactory.buildConversation(sender)
            conversation.context.setSessionData("currency", currency.id.value)
            conversation.begin()
            return true
        }
        setCurrencyName(sender, currency.id, rest.joinToString(" "))
        return true
    }

    private fun setCurrencyName(player: Player, currencyId: CurrencyId, input: String) {
        val newName = input.trim()
        if (newName.isEmpty()) {
            player.sendMessage("${RED}The new name of a currency cannot be blank.")
            return
        }
        val hasForcePermission = player.hasPermission("currencies.force.rename")
        plugin.runCommandTaskAsync(player, "renaming the currency") {
            val playerId = MfPlayerId.fromBukkitPlayer(player)
            val factionService = plugin.medievalFactions.services.factionService
            val playerFaction = factionService.getFaction(playerId)
            val currencyService = plugin.services.currencyService
            val currency = currencyService.getCurrency(currencyId)
            if (currency == null) {
                player.sendMessage("$RED$NO_SUCH_CURRENCY_MESSAGE")
                return@runCommandTaskAsync
            }
            // Every currency already holding the name counts, not just a single match: getCurrency(name)
            // answers null when several do, which would have let yet another take it.
            if (currencyService.currencies.any { it.id != currency.id && it.name.equals(newName, ignoreCase = true) }) {
                player.sendMessage("${RED}There is already a currency with that name.")
                return@runCommandTaskAsync
            }
            val role = playerFaction?.getRole(playerId)
            if (!hasForcePermission && (playerFaction?.id != currency.factionId || role == null || !role.hasPermission(playerFaction, plugin.factionPermissions.changeCurrencyName(currency.id)))) {
                player.sendMessage("${RED}Your role in this faction does not give you permission to change the name of this currency.")
                return@runCommandTaskAsync
            }
            // Applied to the latest stored currency, so a mint saved meanwhile is neither refused nor
            // undone by the rename; the name is checked again there under the creation lock.
            // The coin item's display name follows the rename when it was the currency's name (#182).
            var renamedItem: ItemStack? = null
            val updatedCurrency = currencyService.rename(currency.id, newName) { latest ->
                renamedCoinItem(latest, newName).also { renamedItem = it }
            }.onFailure {
                if (it.reason.type == CONFLICT) {
                    player.sendMessage("${RED}There is already a currency with that name.")
                    return@runCommandTaskAsync
                }
                player.sendMessage("${RED}Failed to save currency.")
                plugin.logger.log(Level.SEVERE, "Failed to save currency: ${it.reason.message}", it.reason.cause)
                return@runCommandTaskAsync
            }
            player.sendMessage("${GREEN}Currency name changed from ${currency.name} to ${updatedCurrency.name}.")
            plugin.runCommandTaskSync(player, "showing the renamed currency") {
                if (renamedItem != null) {
                    plugin.server.onlinePlayers.forEach { CoinNameRefreshListener.refreshPlayer(plugin, it) }
                }
                if (player.isOnline) player.performCommand("currency info ${currency.id.value}")
            }
        }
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
}