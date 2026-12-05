package com.dansplugins.currencies.command.currency.set.name

import com.dansplugins.currencies.currency.stubUpdatesThroughSave
import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.item.mockCoinItem
import com.dansplugins.factionsystem.faction.MfFaction
import com.dansplugins.factionsystem.faction.MfFactionId
import com.dansplugins.factionsystem.faction.role.MfFactionRole
import com.dansplugins.factionsystem.failure.ServiceFailure
import com.dansplugins.factionsystem.failure.ServiceFailureType.CONFLICT
import com.dansplugins.factionsystem.failure.ServiceFailureType.GENERAL
import com.dansplugins.factionsystem.player.MfPlayerId
import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.mockk.CapturingSlot
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.bukkit.ChatColor.GREEN
import org.bukkit.ChatColor.RED
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.conversations.Conversation
import org.bukkit.entity.Player
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class CurrencySetNameCommandTest {

    private val gold = Currency(id = CurrencyId("gold"), factionId = MfFactionId("faction"), name = "Gold", item = mockk(relaxed = true))
    private val shinyGold = Currency(id = CurrencyId("shiny-gold"), factionId = MfFactionId("faction"), name = "Shiny Gold", item = mockk(relaxed = true))
    private val silver = Currency(id = CurrencyId("silver"), factionId = MfFactionId("faction"), name = "Silver", item = mockk(relaxed = true))

    private val plugin = mockk<Currencies>(relaxed = true) {
        every { name } returns "currencies"
    }
    private val currencyService = plugin.services.currencyService

    // Changes to a currency go through CurrencyService.update / rename; see stubUpdatesThroughSave.
    init {
        currencyService.stubUpdatesThroughSave()
    }
    private val bukkitCommand = mockk<Command>(relaxed = true)
    private val setNameCommand = CurrencySetNameCommand(plugin)

    private fun player(permitted: Boolean = true, forced: Boolean = false) = mockk<Player>(relaxed = true) {
        every { hasPermission("currencies.rename") } returns permitted
        every { hasPermission("currencies.force.rename") } returns forced
        every { uniqueId } returns UUID.randomUUID()
        every { isOnline } returns true
    }

    /**
     * The rename happens on the scheduler's async thread, so the scheduled task is captured and run
     * here rather than only asserting that something was scheduled. The follow-up `/currency info`
     * is scheduled back onto the main thread, and is captured and run the same way.
     */
    private fun messagesSentBy(sender: CommandSender, vararg args: String): List<String> {
        val messages = mutableListOf<String>()
        every { sender.sendMessage(capture(messages)) } returns Unit
        captureAndRunScheduledTasks { assertTrue(setNameCommand.onCommand(sender, bukkitCommand, "name", args)) }
        return messages
    }

    private fun captureAndRunScheduledTasks(action: () -> Unit) {
        val asyncTask = slot<Runnable>()
        val syncTask = slot<Runnable>()
        every { plugin.server.scheduler.runTaskAsynchronously(plugin, capture(asyncTask)) } returns mockk(relaxed = true)
        every { plugin.server.scheduler.runTask(plugin, capture(syncTask)) } returns mockk(relaxed = true)
        action()
        if (asyncTask.isCaptured) asyncTask.captured.run()
        if (syncTask.isCaptured) syncTask.captured.run()
    }

    /**
     * Stubs the currency lookup for both of the service's overloads, matching the real service: the
     * id lookup is exact and the name lookup ignores case.
     */
    private fun currencyLookupReturns(vararg currencies: Currency) {
        // The CurrencyId value class is erased to its String value by the time mockk sees the argument.
        every { currencyService.getCurrency(any<CurrencyId>()) } answers { currencies.singleOrNull { it.id.value == firstArg<String>() } }
        every { currencyService.getCurrency(any<String>()) } answers { currencies.singleOrNull { it.name.equals(firstArg<String>(), ignoreCase = true) } }
        // Names are matched against the whole list, so that a name shared by several currencies is reported as ambiguous.
        every { currencyService.currencies } returns currencies.toList()
    }

    private fun playerFaction(
        factionId: MfFactionId = MfFactionId("faction"),
        role: MfFactionRole? = mockk(relaxed = true) { every { hasPermission(any(), any()) } returns true }
    ): MfFaction {
        val faction = mockk<MfFaction>(relaxed = true) {
            every { id } returns factionId
            every { getRole(any<MfPlayerId>()) } returns role
        }
        every { plugin.medievalFactions.services.factionService.getFaction(any<MfPlayerId>()) } returns faction
        return faction
    }

    private fun savesSucceed(): CapturingSlot<Currency> {
        val saved = slot<Currency>()
        every { currencyService.save(capture(saved)) } answers { Success(saved.captured) }
        return saved
    }

    @Test
    fun `senders without the rename permission are refused`() {
        assertEquals(
            listOf("${RED}You do not have permission to rename currencies."),
            messagesSentBy(player(permitted = false), "Gold", "Silver")
        )
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `non-players are refused even when permitted`() {
        val console = mockk<CommandSender>(relaxed = true) {
            every { hasPermission("currencies.rename") } returns true
        }
        assertEquals(
            listOf("${RED}You must be a player to rename currencies."),
            messagesSentBy(console, "Gold", "Silver")
        )
    }

    @Test
    fun `usage message is sent when no currency is given`() {
        assertEquals(
            listOf("${RED}Usage: /currency set name [currency name] (new currency name)"),
            messagesSentBy(player())
        )
    }

    @Test
    fun `an unrecognised currency is reported`() {
        currencyLookupReturns(gold)
        playerFaction()
        assertEquals(
            listOf("${RED}There is no currency by that name."),
            messagesSentBy(player(), "Bronze", "Copper")
        )
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `a new name already taken by another currency is refused`() {
        currencyLookupReturns(gold, silver)
        playerFaction()
        assertEquals(
            listOf("${RED}There is already a currency with that name."),
            messagesSentBy(player(), "Gold", "silver")
        )
        verify(exactly = 0) { currencyService.save(any()) }
    }

    /**
     * The clash check's name lookup ignores case, so it finds the currency being renamed itself; that
     * match is not a clash (#235).
     */
    @Test
    fun `changing only the capitalization of a currency's name renames it`() {
        currencyLookupReturns(gold)
        playerFaction()
        val saved = savesSucceed()
        assertEquals(
            listOf("${GREEN}Currency name changed from Gold to GOLD."),
            messagesSentBy(player(), "Gold", "GOLD")
        )
        assertEquals(gold.copy(name = "GOLD"), saved.captured)
    }

    @Test
    fun `a player in a different faction is refused`() {
        currencyLookupReturns(gold)
        playerFaction(factionId = MfFactionId("other-faction"))
        assertEquals(
            listOf("${RED}Your role in this faction does not give you permission to change the name of this currency."),
            messagesSentBy(player(), "Gold", "Platinum")
        )
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `a player in no faction is refused`() {
        currencyLookupReturns(gold)
        every { plugin.medievalFactions.services.factionService.getFaction(any<MfPlayerId>()) } returns null
        assertEquals(
            listOf("${RED}Your role in this faction does not give you permission to change the name of this currency."),
            messagesSentBy(player(), "Gold", "Platinum")
        )
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `a player with no role in the owning faction is refused`() {
        currencyLookupReturns(gold)
        playerFaction(role = null)
        assertEquals(
            listOf("${RED}Your role in this faction does not give you permission to change the name of this currency."),
            messagesSentBy(player(), "Gold", "Platinum")
        )
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `a player whose role lacks the change-name permission is refused`() {
        currencyLookupReturns(gold)
        playerFaction(role = mockk(relaxed = true) { every { hasPermission(any(), any()) } returns false })
        assertEquals(
            listOf("${RED}Your role in this faction does not give you permission to change the name of this currency."),
            messagesSentBy(player(), "Gold", "Platinum")
        )
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `renaming saves the currency under the new name and shows its info`() {
        currencyLookupReturns(gold)
        playerFaction()
        val saved = savesSucceed()
        val sender = player()
        assertEquals(
            listOf("${GREEN}Currency name changed from Gold to Platinum."),
            messagesSentBy(sender, "Gold", "Platinum")
        )
        assertEquals(gold.copy(name = "Platinum"), saved.captured)
        verify { sender.performCommand("currency info gold") }
    }

    @Test
    fun `renaming gives the coin item the new name when it carried the old one, and updates coins held online (#182)`() {
        val item = mockCoinItem("gold", displayName = "Gold")
        val coinGold = gold.copy(item = item)
        currencyLookupReturns(coinGold)
        playerFaction()
        val saved = savesSucceed()
        val online = mockk<Player>(relaxed = true)
        every { plugin.server.onlinePlayers } returns listOf(online)
        messagesSentBy(player(), "Gold", "Platinum")
        assertEquals("Platinum", saved.captured.name)
        item.itemMeta!!.let { meta -> verify(exactly = 1) { meta.setDisplayName("Platinum") } }
        verify(exactly = 1) { online.inventory }
    }

    @Test
    fun `renaming leaves a coin item with its own name alone`() {
        val item = mockCoinItem("gold", displayName = "Shiny Nugget")
        val coinGold = gold.copy(item = item)
        currencyLookupReturns(coinGold)
        playerFaction()
        val saved = savesSucceed()
        val server = plugin.server
        messagesSentBy(player(), "Gold", "Platinum")
        assertEquals(coinGold.copy(name = "Platinum"), saved.captured)
        item.itemMeta!!.let { meta -> verify(exactly = 0) { meta.setDisplayName(any()) } }
        verify(exactly = 0) { server.onlinePlayers }
    }

    @Test
    fun `the currency may be given by its id`() {
        currencyLookupReturns(shinyGold)
        playerFaction()
        val saved = savesSucceed()
        assertEquals(
            listOf("${GREEN}Currency name changed from Shiny Gold to Platinum."),
            messagesSentBy(player(), "shiny-gold", "Platinum")
        )
        assertEquals(shinyGold.copy(name = "Platinum"), saved.captured)
    }

    @Test
    fun `every argument after the currency is joined into the new name`() {
        currencyLookupReturns(gold)
        playerFaction()
        val saved = savesSucceed()
        messagesSentBy(player(), "Gold", "Royal", "Gold", "Crown")
        assertEquals(gold.copy(name = "Royal Gold Crown"), saved.captured)
    }

    /**
     * Bukkit splits on spaces before the plugin sees the arguments, so the quoted form arrives as
     * separate arguments with the quote characters still attached.
     */
    @Test
    fun `a quoted multi-word currency name is resolved`() {
        currencyLookupReturns(shinyGold)
        playerFaction()
        val saved = savesSucceed()
        assertEquals(
            listOf("${GREEN}Currency name changed from Shiny Gold to Dull Gold."),
            messagesSentBy(player(), "\"Shiny", "Gold\"", "\"Dull", "Gold\"")
        )
        assertEquals(shinyGold.copy(name = "Dull Gold"), saved.captured)
    }

    /** #304: the leading arguments that name a currency are the currency, whether quoted or not. */
    @Test
    fun `an unquoted multi-word currency name is resolved`() {
        currencyLookupReturns(shinyGold)
        playerFaction()
        val saved = savesSucceed()
        assertEquals(
            listOf("${GREEN}Currency name changed from Shiny Gold to Dull Gold."),
            messagesSentBy(player(), "Shiny", "Gold", "Dull", "Gold")
        )
        assertEquals(shinyGold.copy(name = "Dull Gold"), saved.captured)
    }

    /**
     * #304: with both `Gold` and `Gold Coin`, `/currency rename Gold Coin Silver Coin` used to rename
     * `Gold` to `Coin Silver Coin`. Either reading is possible, so nothing is renamed.
     */
    @Test
    fun `an unquoted name that could mean two currencies is refused without renaming either`() {
        val goldCoin = Currency(id = CurrencyId("gold-coin"), factionId = MfFactionId("faction"), name = "Gold Coin", item = mockk(relaxed = true))
        currencyLookupReturns(gold, goldCoin)
        playerFaction()
        assertEquals(
            listOf(
                "${RED}That could mean more than one currency: Gold (id gold), Gold Coin (id gold-coin). " +
                    "Wrap the currency's name in double quotes, or give its id instead."
            ),
            messagesSentBy(player(forced = true), "Gold", "Coin", "Silver", "Coin")
        )
        verify(exactly = 0) { currencyService.save(any()) }
        verify(exactly = 0) { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) }
    }

    @Test
    fun `quoting the currency name settles which currency is meant`() {
        val goldCoin = Currency(id = CurrencyId("gold-coin"), factionId = MfFactionId("faction"), name = "Gold Coin", item = mockk(relaxed = true))
        currencyLookupReturns(gold, goldCoin)
        playerFaction()
        val saved = savesSucceed()
        messagesSentBy(player(), "\"Gold", "Coin\"", "Silver", "Coin")
        assertEquals(goldCoin.copy(name = "Silver Coin"), saved.captured)
    }

    @Test
    fun `a currency name shared by several currencies is reported as ambiguous rather than missing`() {
        val otherGold = Currency(id = CurrencyId("other-gold"), factionId = MfFactionId("faction"), name = "GOLD", item = mockk(relaxed = true))
        currencyLookupReturns(gold, otherGold)
        playerFaction()
        val messages = messagesSentBy(player(), "Gold", "Platinum")
        assertEquals(1, messages.size)
        assertTrue(messages.single().startsWith("${RED}That could mean more than one currency"), messages.single())
        verify(exactly = 0) { currencyService.save(any()) }
    }

    /** The clash check used getCurrency(name), which answers null when two currencies already share the name. */
    @Test
    fun `a new name already held by several other currencies is refused`() {
        val otherSilver = Currency(id = CurrencyId("other-silver"), factionId = MfFactionId("faction"), name = "SILVER", item = mockk(relaxed = true))
        currencyLookupReturns(gold, silver, otherSilver)
        playerFaction()
        assertEquals(
            listOf("${RED}There is already a currency with that name."),
            messagesSentBy(player(), "Gold", "Silver")
        )
        verify(exactly = 0) { currencyService.save(any()) }
    }

    /** Bukkit hands a trailing space over as an empty argument, which used to rename the currency to an empty name. */
    @Test
    fun `a trailing space prompts for the new name instead of renaming to an empty name`() {
        currencyLookupReturns(gold)
        val sender = player()
        val conversation = conversationStartedBy(sender, "Gold", "")
        assertEquals("gold", conversation.context.getSessionData("currency"))
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `a blank prompted name is refused`() {
        currencyLookupReturns(gold)
        playerFaction()
        val sender = player()
        val messages = mutableListOf<String>()
        every { sender.sendMessage(capture(messages)) } returns Unit
        val conversation = conversationStartedBy(sender, "Gold")
        captureAndRunScheduledTasks { conversation.acceptInput("   ") }
        assertTrue(messages.contains("${RED}The new name of a currency cannot be blank."))
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `an unquoted multi-word currency name with no new name prompts for it`() {
        currencyLookupReturns(shinyGold)
        val conversation = conversationStartedBy(player(), "Shiny", "Gold")
        assertEquals("shiny-gold", conversation.context.getSessionData("currency"))
    }

    @Test
    fun `an unexpected error is reported in red and logged instead of escaping the task`() {
        currencyLookupReturns(gold)
        playerFaction()
        val error = IllegalStateException("boom")
        every { currencyService.save(any()) } throws error
        assertEquals(
            listOf("${RED}Something went wrong while renaming the currency. The error has been logged for the server staff."),
            messagesSentBy(player(), "Gold", "Platinum")
        )
        verify { plugin.logger.log(java.util.logging.Level.SEVERE, any<String>(), error) }
    }

    @Test
    fun `the force permission bypasses the faction check`() {
        currencyLookupReturns(gold)
        every { plugin.medievalFactions.services.factionService.getFaction(any<MfPlayerId>()) } returns null
        val saved = savesSucceed()
        assertEquals(
            listOf("${GREEN}Currency name changed from Gold to Platinum."),
            messagesSentBy(player(forced = true), "Gold", "Platinum")
        )
        assertEquals(gold.copy(name = "Platinum"), saved.captured)
    }

    @Test
    fun `the force permission does not bypass the name clash check`() {
        currencyLookupReturns(gold, silver)
        assertEquals(
            listOf("${RED}There is already a currency with that name."),
            messagesSentBy(player(forced = true), "Gold", "Silver")
        )
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `a failure to save leaves the sender told the save failed`() {
        currencyLookupReturns(gold)
        playerFaction()
        every { currencyService.save(any()) } returns Failure(ServiceFailure(GENERAL, "database unavailable", Exception("database unavailable")))
        val sender = player()
        assertEquals(
            listOf("${RED}Failed to save currency."),
            messagesSentBy(sender, "Gold", "Platinum")
        )
        verify(exactly = 0) { sender.performCommand(any()) }
    }

    /** The name was free when checked, but another currency took it before the rename was saved. */
    @Test
    fun `a name taken between the check and the save is reported as taken`() {
        currencyLookupReturns(gold)
        playerFaction()
        every { currencyService.rename(any(), any(), any()) } returns
            Failure(ServiceFailure(CONFLICT, "There is already a currency named Platinum", IllegalStateException()))
        val sender = player()
        assertEquals(
            listOf("${RED}There is already a currency with that name."),
            messagesSentBy(sender, "Gold", "Platinum")
        )
        verify(exactly = 0) { sender.performCommand(any()) }
    }

    /**
     * Ponder's unquote throws on these, which previously reached the player as an internal error
     * rather than a message (#213). Nothing is renamed either way.
     */
    @Test
    fun `an empty or unbalanced quote is reported as an unrecognised currency`() {
        currencyLookupReturns(gold)
        playerFaction()
        assertEquals(listOf("${RED}There is no currency by that name."), messagesSentBy(player(), "\"\"", "Platinum"))
        assertEquals(listOf("${RED}There is no currency by that name."), messagesSentBy(player(), "\"", "Platinum"))
        verify(exactly = 0) { currencyService.save(any()) }
    }

    /**
     * With no new name the command starts a chat prompt for it instead of renaming. The prompt is
     * driven here through the conversation the player is handed.
     */
    private fun conversationStartedBy(sender: Player, vararg args: String): Conversation {
        val conversation = slot<Conversation>()
        every { sender.beginConversation(capture(conversation)) } returns true
        assertTrue(setNameCommand.onCommand(sender, bukkitCommand, "name", args))
        assertTrue(conversation.isCaptured, "a conversation was not started")
        return conversation.captured
    }

    @Test
    fun `omitting the new name prompts for it instead of renaming`() {
        currencyLookupReturns(gold)
        val sender = player()
        val conversation = conversationStartedBy(sender, "Gold")
        // The prompt keeps the currency's id, so it still finds the currency if its name changes meanwhile.
        assertEquals("gold", conversation.context.getSessionData("currency"))
        verify(exactly = 0) { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) }
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `the prompted name renames the currency`() {
        currencyLookupReturns(gold)
        playerFaction()
        val saved = savesSucceed()
        val sender = player()
        val messages = mutableListOf<String>()
        every { sender.sendMessage(capture(messages)) } returns Unit
        val conversation = conversationStartedBy(sender, "Gold")
        captureAndRunScheduledTasks { conversation.acceptInput("Royal Gold") }
        assertEquals(gold.copy(name = "Royal Gold"), saved.captured)
        assertTrue(messages.contains("${GREEN}Currency name changed from Gold to Royal Gold."))
        assertFalse(messages.contains("${RED}Operation cancelled."))
    }

    @Test
    fun `typing cancel at the prompt abandons the rename`() {
        currencyLookupReturns(gold)
        val sender = player()
        val messages = mutableListOf<String>()
        every { sender.sendMessage(capture(messages)) } returns Unit
        val conversation = conversationStartedBy(sender, "Gold")
        conversation.acceptInput("cancel")
        assertTrue(messages.contains("${RED}Operation cancelled."))
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `every currency is offered by tab completion`() {
        every { currencyService.currencies } returns listOf(gold, shinyGold, silver)
        assertEquals(
            listOf("Gold", "Shiny Gold", "Silver"),
            setNameCommand.onTabComplete(mockk(relaxed = true), bukkitCommand, "name", emptyArray())
        )
    }

    @Test
    fun `tab completion filters currencies by the partial argument and stops after the currency`() {
        every { currencyService.currencies } returns listOf(gold, shinyGold, silver)
        assertEquals(
            listOf("Shiny Gold", "Silver"),
            setNameCommand.onTabComplete(mockk(relaxed = true), bukkitCommand, "name", arrayOf("s"))
        )
        assertEquals(
            emptyList<String>(),
            setNameCommand.onTabComplete(mockk(relaxed = true), bukkitCommand, "name", arrayOf("Gold", "Pl"))
        )
    }
}
