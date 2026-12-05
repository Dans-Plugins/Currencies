package com.dansplugins.currencies.command.currency.set.description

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
import com.dansplugins.factionsystem.player.MfPlayerId
import dev.forkhandles.result4k.onFailure
import org.bukkit.ChatColor
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.conversations.ConversationContext
import org.bukkit.conversations.ConversationFactory
import org.bukkit.conversations.Prompt
import org.bukkit.conversations.StringPrompt
import org.bukkit.entity.Player
import java.util.logging.Level

class CurrencySetDescriptionCommand(private val plugin: Currencies) : CommandExecutor, TabCompleter {
    private val conversationFactory = ConversationFactory(plugin)
        .withModality(true)
        .withFirstPrompt(DescriptionPrompt())
        .withEscapeSequence("cancel")
        .withLocalEcho(false)
        .thatExcludesNonPlayersWithMessage("${ChatColor.RED}You must be a player to modify the description of currencies.")
        .addConversationAbandonedListener { event ->
            if (!event.gracefulExit()) {
                val conversable = event.context.forWhom
                if (conversable is Player) {
                    conversable.sendMessage("${ChatColor.RED}Operation cancelled.")
                }
            }
        }

    private fun setOrContinueDescription(context: ConversationContext, input: String?): Prompt? {
        val conversable = context.forWhom
        if (conversable !is Player) return StringPrompt.END_OF_CONVERSATION
        if (input == null) return StringPrompt.END_OF_CONVERSATION
        if (input == "end") {
            val currencyId = context.getSessionData("currency") as? String ?: return StringPrompt.END_OF_CONVERSATION
            setCurrencyDescription(conversable, CurrencyId(currencyId), context.getSessionData("description") as? String ?: "")
            return StringPrompt.END_OF_CONVERSATION
        }
        context.setSessionData("description", ((context.getSessionData("description") as? String)?.plus(" ") ?: "") + input)
        return ContinueDescriptionPrompt()
    }

    private inner class DescriptionPrompt : StringPrompt() {
        override fun getPromptText(context: ConversationContext): String = "Start writing the new description, type 'cancel' to cancel, or 'end' to finish entering text."
        override fun acceptInput(context: ConversationContext, input: String?): Prompt? = setOrContinueDescription(context, input)
    }

    private inner class ContinueDescriptionPrompt : StringPrompt() {
        override fun getPromptText(context: ConversationContext): String = "Continue writing the new description, type 'cancel' to cancel, or 'end' to finish entering text."
        override fun acceptInput(context: ConversationContext, input: String?): Prompt? = setOrContinueDescription(context, input)
    }

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (!sender.hasPermission("currencies.desc")) {
            sender.sendMessage("${ChatColor.RED}You do not have permission to change the description of currencies.")
            return true
        }
        if (sender !is Player) {
            sender.sendMessage("${ChatColor.RED}You must be a player to change the description of currencies.")
            return true
        }
        val unquotedArgs = args.unquoteSafely()
        if (unquotedArgs.isEmpty()) {
            sender.sendMessage("${ChatColor.RED}Usage: /currency set description [currency name] (new description)")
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
        setCurrencyDescription(sender, currency.id, rest.joinToString(" "))
        return true
    }

    private fun setCurrencyDescription(player: Player, currencyId: CurrencyId, description: String) {
        val hasForcePermission = player.hasPermission("currencies.force.desc")
        plugin.runCommandTaskAsync(player, "changing the currency's description") {
            val playerId = MfPlayerId.fromBukkitPlayer(player)
            val factionService = plugin.medievalFactions.services.factionService
            val playerFaction = factionService.getFaction(playerId)
            val currencyService = plugin.services.currencyService
            val currency = currencyService.getCurrency(currencyId)
            if (currency == null) {
                player.sendMessage("${ChatColor.RED}$NO_SUCH_CURRENCY_MESSAGE")
                return@runCommandTaskAsync
            }
            val role = playerFaction?.getRole(playerId)
            if (!hasForcePermission && (playerFaction?.id != currency.factionId || role == null || !role.hasPermission(playerFaction, plugin.factionPermissions.changeCurrencyDescription(currency.id)))) {
                player.sendMessage("${ChatColor.RED}Your role in this faction does not give you permission to change the description of this currency.")
                return@runCommandTaskAsync
            }
            currencyService.update(currency.id) { it.copy(description = description) }.onFailure {
                player.sendMessage("${ChatColor.RED}Failed to save currency.")
                plugin.logger.log(Level.SEVERE, "Failed to save currency: ${it.reason.message}", it.reason.cause)
                return@runCommandTaskAsync
            }
            player.sendMessage("${ChatColor.GREEN}Currency description updated.")
            plugin.runCommandTaskSync(player, "showing the updated currency") {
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