package com.dansplugins.currencies.command.currency.create

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.command.unquoteSafely
import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.factionsystem.player.MfPlayerId
import com.dansplugins.factionsystem.failure.ServiceFailureType.CONFLICT
import dev.forkhandles.result4k.onFailure
import net.md_5.bungee.api.ChatColor
import net.md_5.bungee.api.chat.ClickEvent
import net.md_5.bungee.api.chat.ClickEvent.Action.RUN_COMMAND
import net.md_5.bungee.api.chat.HoverEvent
import net.md_5.bungee.api.chat.HoverEvent.Action.SHOW_TEXT
import net.md_5.bungee.api.chat.TextComponent
import net.md_5.bungee.api.chat.hover.content.Text
import org.bukkit.ChatColor.GREEN
import org.bukkit.ChatColor.RED
import org.bukkit.NamespacedKey
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType.STRING
import java.util.logging.Level.SEVERE

class CurrencyCreateCommand(private val plugin: Currencies) : CommandExecutor, TabCompleter {
    private val currencyIdKey = NamespacedKey(plugin, "currencyId")

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (!sender.hasPermission("currencies.create")) {
            sender.sendMessage("${RED}You do not have permission to create currencies.")
            return true
        }
        if (sender !is Player) {
            sender.sendMessage("${RED}You must be a player to perform this command.")
            return true
        }
        if (args.isEmpty()) {
            sender.sendMessage("${RED}Usage: /currency create [currency name] (--rename|--no-rename)")
            return true
        }
        val itemInHand = sender.inventory.itemInMainHand
        if (itemInHand.amount == 0 || itemInHand.type.isAir) {
            sender.sendMessage("${RED}You must hold the item you wish to use for this currency.")
            return true
        }
        val currencyId = CurrencyId.generate()
        val item = ItemStack(itemInHand)
        item.amount = 1
        item.itemMeta = (item.itemMeta ?: plugin.server.itemFactory.getItemMeta(item.type))?.apply {
            persistentDataContainer.set(currencyIdKey, STRING, currencyId.value)
        }
        val itemMeta = if (item.hasItemMeta()) item.itemMeta else null
        val displayName = if (itemMeta?.hasDisplayName() == true) itemMeta.displayName else null
        val unquotedArgs = args.unquoteSafely()
        val currencyName = unquotedArgs.filter { it !in listOf("--rename", "--no-rename") }.joinToString(" ")
        if (!unquotedArgs.contains("--rename") && !unquotedArgs.contains("--no-rename")) {
            if (ChatColor.stripColor(displayName) != currencyName) {
                sender.sendMessage("${RED}The item's display name does not match the specified currency name. Would you like to update it to match?")
                sender.spigot().sendMessage(
                    TextComponent("Yes").apply {
                        color = ChatColor.GREEN
                        hoverEvent = HoverEvent(SHOW_TEXT, Text("Click here to use the specified name"))
                        clickEvent = ClickEvent(RUN_COMMAND, "/currency create $currencyName --rename")
                    },
                    TextComponent(" "),
                    TextComponent("No").apply {
                        color = ChatColor.RED
                        hoverEvent = HoverEvent(SHOW_TEXT, Text("Click here to use the name of the item"))
                        clickEvent = ClickEvent(RUN_COMMAND, "/currency create $currencyName --no-rename")
                    }
                )
                return true
            }
        } else if (unquotedArgs.contains("--rename")) {
            if (itemMeta != null) {
                itemMeta.setDisplayName(currencyName)
                item.itemMeta = itemMeta
            }
        }
        if (currencyName.isBlank()) {
            sender.sendMessage("${RED}Usage: /currency create [currency name] (--rename|--no-rename)")
            return true
        }
        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            try {
                createCurrency(sender, currencyId, currencyName, item)
            } catch (e: Throwable) {
                // Nothing that goes wrong here may reach the console as an unexplained task
                // exception while the player hears nothing, as the NullPointerException behind a
                // player report did. Throwable rather than Exception, so that a NoSuchMethodError
                // from a Medieval Factions API change is caught and reported too.
                plugin.logger.log(SEVERE, "Failed to create currency $currencyName: $e", e)
                val saved = plugin.services.currencyService.getCurrency(currencyId) != null
                sender.sendMessage(
                    if (saved) "${RED}The currency was created, but something went wrong afterwards. Please tell a server administrator."
                    else "${RED}Something went wrong, so the currency was not created. Please tell a server administrator."
                )
            }
        })
        return true
    }

    private fun createCurrency(sender: Player, currencyId: CurrencyId, currencyName: String, item: ItemStack) {
        val factionService = plugin.medievalFactions.services.factionService
        val playerId = MfPlayerId.fromBukkitPlayer(sender)
        val faction = factionService.getFaction(playerId)
        if (faction == null) {
            sender.sendMessage("${RED}You must be in a faction to create a currency.")
            return
        }
        val role = faction.getRole(playerId)
        if (role == null || !role.hasPermission(faction, plugin.factionPermissions.createCurrency)) {
            sender.sendMessage("${RED}Your role in this faction does not give you permission to create currencies.")
            return
        }
        val currencyService = plugin.services.currencyService
        // isNameTaken rather than getCurrency(name), which finds nothing when two currencies share a name.
        if (currencyService.isNameTaken(currencyName)) {
            sender.sendMessage("${RED}There is already a currency with that name.")
            return
        }
        // The faction's per-currency permissions are saved before the currency, so that a failed
        // faction save leaves no currency behind without them (#254). Their names are built from the
        // ID alone, since the currency cannot be looked up until it has been saved.
        val factionWithPermissions = plugin.factionPermissions.withCurrencyPermissions(faction, currencyId)
        if (factionWithPermissions != null) {
            factionService.save(factionWithPermissions).onFailure {
                sender.sendMessage("${RED}Failed to save faction, so the currency was not created.")
                plugin.logger.log(SEVERE, "Failed to save faction: ${it.reason.message}", it.reason.cause)
                return
            }
        }
        // create() checks the name again and saves under one lock, so two creations of the same name
        // at once cannot both succeed.
        currencyService.create(Currency(
            id = currencyId,
            name = currencyName,
            factionId = faction.id,
            item = item
        )).onFailure {
            if (it.reason.type == CONFLICT) {
                sender.sendMessage("${RED}There is already a currency with that name.")
            } else {
                sender.sendMessage("${RED}Failed to save currency.")
                plugin.logger.log(SEVERE, "Failed to save currency: ${it.reason.message}", it.reason.cause)
            }
            return
        }
        sender.sendMessage("${GREEN}Currency created.")
    }

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        alias: String,
        args: Array<out String>
    ) = emptyList<String>()
}
