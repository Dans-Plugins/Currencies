package com.dansplugins.currencies.command.currency.mint

import com.dansplugins.currencies.journal.CoinLedger
import com.dansplugins.currencies.coinpurse.CoinpurseSaves
import org.bukkit.World
import com.dansplugins.currencies.currency.CurrencyStatus
import com.dansplugins.currencies.currency.CurrencyUpdateRefusedException
import com.dansplugins.currencies.persistence.WritesInFlight
import com.dansplugins.factionsystem.failure.ServiceFailureType.RULES_VIOLATION
import com.dansplugins.currencies.currency.stubUpdatesThroughSave
import com.dansplugins.currencies.currency.stubReserveMintThroughSave
import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.currency.CurrencyStatus.RETIRED
import com.dansplugins.factionsystem.faction.MfFaction
import com.dansplugins.factionsystem.faction.MfFactionId
import com.dansplugins.factionsystem.faction.role.MfFactionRole
import com.dansplugins.factionsystem.failure.ServiceFailure
import com.dansplugins.factionsystem.failure.ServiceFailureType.CONFLICT
import com.dansplugins.factionsystem.failure.ServiceFailureType.GENERAL
import com.dansplugins.factionsystem.player.MfPlayer
import com.dansplugins.factionsystem.player.MfPlayerId
import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import org.bukkit.ChatColor.GREEN
import org.bukkit.ChatColor.RED
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

class CurrencyMintCommandTest {

    private fun goldIngot() = mockk<ItemStack>(relaxed = true) {
        every { hasItemMeta() } returns false
        every { type } returns Material.GOLD_INGOT
        every { amount } returns 1
    }

    private val gold = Currency(id = CurrencyId("gold"), factionId = MfFactionId("faction"), name = "Gold", item = goldIngot(), amount = 100)
    private val shinyGold = Currency(id = CurrencyId("shiny-gold"), factionId = MfFactionId("faction"), name = "Shiny Gold", item = goldIngot())
    private val silver = Currency(id = CurrencyId("silver"), factionId = MfFactionId("faction"), name = "Silver", item = goldIngot(), status = RETIRED)

    private val plugin = mockk<Currencies>(relaxed = true) {
        every { name } returns "currencies"
    }
    private val currencyService = plugin.services.currencyService

    // Changes to a currency go through CurrencyService.update / rename; see stubUpdatesThroughSave.
    init {
        currencyService.stubUpdatesThroughSave()
        currencyService.stubReserveMintThroughSave()
    }
    private val playerService = plugin.medievalFactions.services.playerService
    private val bukkitCommand = mockk<Command>(relaxed = true)
    private val mintCommand = CurrencyMintCommand(plugin)

    private val playerUuid = UUID.randomUUID()
    private val mfPlayer = MfPlayer(id = MfPlayerId(playerUuid.toString()), name = "Minter", power = 10.0)

    /**
     * The command hops between the scheduler's async and main threads three times, so every
     * scheduled task is run as soon as it is scheduled rather than only asserting that it was.
     */
    @BeforeEach
    fun runScheduledTasksInline() {
        every { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) } answers {
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }
        every { plugin.server.scheduler.runTask(plugin, any<Runnable>()) } answers {
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }
        every { playerService.getPlayer(any<MfPlayerId>()) } returns mfPlayer
        every { currencyService.save(any()) } answers { Success(firstArg()) }
    }

    private val inventory = mockk<PlayerInventory>(relaxed = true) {
        every { addItem(*anyVararg()) } returns hashMapOf()
    }

    private fun player(permitted: Boolean = true) = mockk<Player>(relaxed = true) {
        every { isOnline } returns true
        every { hasPermission("currencies.mint") } returns permitted
        every { uniqueId } returns playerUuid
        every { inventory } returns this@CurrencyMintCommandTest.inventory
    }

    private fun messagesSentBy(sender: CommandSender, vararg args: String): List<String> {
        val messages = mutableListOf<String>()
        every { sender.sendMessage(capture(messages)) } returns Unit
        assertTrue(mintCommand.onCommand(sender, bukkitCommand, "mint", args))
        return messages
    }

    /**
     * Stubs the currency lookup for both of the service's overloads, since the command tries the
     * first argument as a currency id before falling back to a joined currency name.
     */
    private fun currencyLookupReturns(vararg currencies: Currency) {
        // The CurrencyId value class is erased to its String value by the time mockk sees the argument.
        every { currencyService.getCurrency(any<CurrencyId>()) } answers { currencies.singleOrNull { it.id.value == firstArg<String>() } }
        every { currencyService.getCurrency(any<String>()) } answers { currencies.singleOrNull { it.name.equals(firstArg<String>(), ignoreCase = true) } }
    }

    private fun factionOwning(
        currency: Currency,
        factionId: MfFactionId = currency.factionId,
        role: MfFactionRole? = mockk(relaxed = true) { every { hasPermission(any(), any()) } returns true }
    ): MfFaction {
        val faction = mockk<MfFaction>(relaxed = true) {
            every { id } returns factionId
            every { getRole(any<MfPlayerId>()) } returns role
        }
        every { plugin.medievalFactions.services.factionService.getFaction(any<MfPlayerId>()) } returns faction
        return faction
    }

    private fun config(powerCostEnabled: Boolean = false, powerCost: Double = 0.0, itemCostEnabled: Boolean = false) {
        every { plugin.config.getBoolean("currencies.powerCostEnabled") } returns powerCostEnabled
        every { plugin.config.getDouble("currencies.powerCost") } returns powerCost
        every { plugin.config.getBoolean("currencies.itemCostEnabled") } returns itemCostEnabled
    }

    private fun itemsGiven(): List<ItemStack> {
        val given = mutableListOf<ItemStack>()
        verify { inventory.addItem(capture(given)) }
        return given
    }

    private fun savedCurrency(): Currency {
        val saved = slot<Currency>()
        verify { currencyService.save(capture(saved)) }
        return saved.captured
    }

    @Test
    fun `senders without the mint permission are refused`() {
        assertEquals(
            listOf("${RED}You do not have permission to mint currencies."),
            messagesSentBy(player(permitted = false), "Gold")
        )
    }

    @Test
    fun `non-players are refused even when permitted`() {
        val console = mockk<CommandSender>(relaxed = true) {
            every { hasPermission("currencies.mint") } returns true
        }
        assertEquals(
            listOf("${RED}You must be a player to mint currencies."),
            messagesSentBy(console, "Gold")
        )
    }

    @Test
    fun `usage message is sent when no currency is given`() {
        assertEquals(
            listOf("${RED}Usage: /currency mint [currency] (amount)"),
            messagesSentBy(player())
        )
    }

    @Test
    fun `an unrecognised currency is reported and nothing is minted`() {
        currencyLookupReturns(gold)
        val sender = player()
        assertEquals(
            listOf("${RED}There is no currency by that name."),
            messagesSentBy(sender, "Bronze", "5")
        )
        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `a retired currency cannot be minted`() {
        currencyLookupReturns(silver)
        factionOwning(silver)
        assertEquals(
            listOf("${RED}That currency is no longer active."),
            messagesSentBy(player(), "Silver")
        )
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `a player in a different faction is refused`() {
        currencyLookupReturns(gold)
        factionOwning(gold, factionId = MfFactionId("other-faction"))
        assertEquals(
            listOf("${RED}Your role in this faction does not give you permission to mint this currency."),
            messagesSentBy(player(), "Gold")
        )
    }

    @Test
    fun `a player in no faction is refused`() {
        currencyLookupReturns(gold)
        every { plugin.medievalFactions.services.factionService.getFaction(any<MfPlayerId>()) } returns null
        assertEquals(
            listOf("${RED}Your role in this faction does not give you permission to mint this currency."),
            messagesSentBy(player(), "Gold")
        )
    }

    @Test
    fun `a player with no role in the owning faction is refused`() {
        currencyLookupReturns(gold)
        factionOwning(gold, role = null)
        assertEquals(
            listOf("${RED}Your role in this faction does not give you permission to mint this currency."),
            messagesSentBy(player(), "Gold")
        )
    }

    @Test
    fun `a player whose role lacks the mint permission is refused`() {
        currencyLookupReturns(gold)
        factionOwning(gold, role = mockk(relaxed = true) { every { hasPermission(any(), any()) } returns false })
        val sender = player()
        assertEquals(
            listOf("${RED}Your role in this faction does not give you permission to mint this currency."),
            messagesSentBy(sender, "Gold")
        )
        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `minting without an amount mints one coin`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        val sender = player()
        assertEquals(listOf("${GREEN}Minted 1 x Gold."), messagesSentBy(sender, "Gold"))
        assertEquals(listOf(1), itemsGiven().map(ItemStack::getAmount))
        assertEquals(gold.copy(amount = 101), savedCurrency())
    }

    @Test
    fun `minting an amount gives that many coins and adds them to the minted total`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        val sender = player()
        assertEquals(listOf("${GREEN}Minted 10 x Gold."), messagesSentBy(sender, "Gold", "10"))
        val given = itemsGiven().single()
        assertEquals(Material.GOLD_INGOT, given.type)
        assertEquals(10, given.amount)
        assertEquals(gold.copy(amount = 110), savedCurrency())
    }

    @Test
    fun `a currency id is resolved`() {
        config()
        currencyLookupReturns(shinyGold)
        factionOwning(shinyGold)
        assertEquals(listOf("${GREEN}Minted 3 x Shiny Gold."), messagesSentBy(player(), "shiny-gold", "3"))
        assertEquals(shinyGold.copy(amount = 3), savedCurrency())
    }

    @Test
    fun `a multi-word currency name is resolved with the trailing amount removed`() {
        config()
        currencyLookupReturns(shinyGold)
        factionOwning(shinyGold)
        assertEquals(listOf("${GREEN}Minted 3 x Shiny Gold."), messagesSentBy(player(), "Shiny", "Gold", "3"))
        assertEquals(shinyGold.copy(amount = 3), savedCurrency())
    }

    @Test
    fun `a multi-word currency name without an amount mints one coin`() {
        config()
        currencyLookupReturns(shinyGold)
        factionOwning(shinyGold)
        assertEquals(listOf("${GREEN}Minted 1 x Shiny Gold."), messagesSentBy(player(), "Shiny", "Gold"))
        assertEquals(shinyGold.copy(amount = 1), savedCurrency())
    }

    /**
     * Bukkit splits on spaces before the plugin sees the arguments, so the quoted form arrives as
     * separate arguments with the quote characters still attached.
     */
    @Test
    fun `a quoted multi-word currency name is resolved`() {
        config()
        currencyLookupReturns(shinyGold)
        factionOwning(shinyGold)
        assertEquals(listOf("${GREEN}Minted 2 x Shiny Gold."), messagesSentBy(player(), "\"Shiny", "Gold\"", "2"))
        assertEquals(shinyGold.copy(amount = 2), savedCurrency())
    }

    @Test
    fun `coins that do not fit in the inventory are dropped at the player's feet`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        val overflow = mockk<ItemStack>()
        val location = mockk<Location>()
        val sender = player()
        every { inventory.addItem(*anyVararg()) } returns hashMapOf(0 to overflow)
        every { sender.location } returns location
        messagesSentBy(sender, "Gold", "64")
        verify { sender.world.dropItem(location, overflow) }
    }

    @Test
    fun `a player without enough power is refused when minting costs power`() {
        config(powerCostEnabled = true, powerCost = 2.0)
        currencyLookupReturns(gold)
        factionOwning(gold)
        val sender = player()
        assertEquals(
            listOf("${RED}You need at least 12.0 power to mint 6 Gold"),
            messagesSentBy(sender, "Gold", "6")
        )
        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        verify(exactly = 0) { playerService.save(any()) }
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `minting deducts power per coin when minting costs power`() {
        config(powerCostEnabled = true, powerCost = 2.0)
        currencyLookupReturns(gold)
        factionOwning(gold)
        val savedPlayer = slot<MfPlayer>()
        every { playerService.save(capture(savedPlayer)) } answers { Success(savedPlayer.captured) }
        assertEquals(listOf("${GREEN}Minted 5 x Gold."), messagesSentBy(player(), "Gold", "5"))
        assertEquals(mfPlayer.copy(power = 0.0), savedPlayer.captured)
        assertEquals(gold.copy(amount = 105), savedCurrency())
    }

    @Test
    fun `a failure to save the player's power leaves the minted total unchanged`() {
        config(powerCostEnabled = true, powerCost = 1.0)
        currencyLookupReturns(gold)
        factionOwning(gold)
        every { playerService.save(any()) } returns Failure(ServiceFailure(GENERAL, "database unavailable", Exception("database unavailable")))
        assertEquals(listOf("${RED}Failed to save player information."), messagesSentBy(player(), "Gold", "1"))
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `a player without enough items is refused when minting costs items`() {
        config(itemCostEnabled = true)
        currencyLookupReturns(gold)
        factionOwning(gold)
        val sender = player()
        every { inventory.containsAtLeast(any(), 4) } returns false
        assertEquals(
            listOf("${RED}You need at least 4 x gold ingot to mint 4 Gold"),
            messagesSentBy(sender, "Gold", "4")
        )
        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `minting consumes one of the currency's item type per coin when minting costs items`() {
        config(itemCostEnabled = true)
        currencyLookupReturns(gold)
        factionOwning(gold)
        val sender = player()
        every { inventory.containsAtLeast(any(), 4) } returns true
        val removed = mutableListOf<ItemStack>()
        every { inventory.removeItem(capture(removed)) } returns hashMapOf()
        assertEquals(listOf("${GREEN}Minted 4 x Gold."), messagesSentBy(sender, "Gold", "4"))
        // ItemStack equality consults the server's item factory, which is absent under test.
        assertEquals(listOf(Material.GOLD_INGOT to 4), removed.map { it.type to it.amount })
        assertEquals(gold.copy(amount = 104), savedCurrency())
    }

    @Test
    fun `no items are consumed when minting does not cost items`() {
        config(itemCostEnabled = false)
        currencyLookupReturns(gold)
        factionOwning(gold)
        val sender = player()
        messagesSentBy(sender, "Gold", "4")
        verify(exactly = 0) { inventory.removeItem(*anyVararg()) }
    }

    @Test
    fun `a failure to save the currency leaves the sender told the save failed`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        every { currencyService.save(any()) } returns Failure(ServiceFailure(GENERAL, "database unavailable", Exception("database unavailable")))
        assertEquals(listOf("${RED}Failed to save currency."), messagesSentBy(player(), "Gold"))
    }

    private val saveFailure = Failure(ServiceFailure(GENERAL, "database unavailable", Exception("database unavailable")))

    /** Makes the player service behave like a store: the player read back is the one last saved. */
    private fun storedPlayers(): MutableList<MfPlayer> {
        val saved = mutableListOf<MfPlayer>()
        every { playerService.save(any()) } answers {
            saved += firstArg<MfPlayer>()
            Success(firstArg())
        }
        every { playerService.getPlayer(any<MfPlayerId>()) } answers { saved.lastOrNull() ?: mfPlayer }
        return saved
    }

    /** #296: coins were given before the minted total was saved, so they were kept when it failed. */
    @Test
    fun `no coins are given when the currency cannot be saved`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        every { currencyService.save(any()) } returns saveFailure
        assertEquals(listOf("${RED}Failed to save currency."), messagesSentBy(player(), "Gold", "5"))
        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
    }

    /** #296: coins were given before the power cost was saved, so they were kept when it failed. */
    @Test
    fun `no coins are given when the player's power cannot be saved`() {
        config(powerCostEnabled = true, powerCost = 1.0)
        currencyLookupReturns(gold)
        factionOwning(gold)
        every { playerService.save(any()) } returns saveFailure
        assertEquals(listOf("${RED}Failed to save player information."), messagesSentBy(player(), "Gold", "5"))
        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
    }

    /** #296: power was deducted and kept when the minted total then failed to save. */
    @Test
    fun `the power cost is refunded when the currency cannot be saved`() {
        config(powerCostEnabled = true, powerCost = 1.0)
        currencyLookupReturns(gold)
        factionOwning(gold)
        val savedPlayers = storedPlayers()
        every { currencyService.save(any()) } returns saveFailure
        assertEquals(listOf("${RED}Failed to save currency."), messagesSentBy(player(), "Gold", "4"))
        assertEquals(listOf(6.0, 10.0), savedPlayers.map(MfPlayer::power))
        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
    }

    /**
     * On Medieval Factions 11.2.0 the player's power was changed through a `copy` signature that
     * no longer exists, so the save threw after the item cost had been taken. Anything thrown
     * while the mint is recorded now counts as a failed mint, and the items are handed back.
     */
    @Test
    fun `the item cost is handed back and the player told when recording the mint throws`() {
        config(powerCostEnabled = true, powerCost = 1.0, itemCostEnabled = true)
        currencyLookupReturns(gold)
        factionOwning(gold)
        every { inventory.containsAtLeast(any(), 4) } returns true
        every { inventory.removeItem(*anyVararg()) } returns hashMapOf()
        every { playerService.save(any()) } throws NoSuchMethodError("MfPlayer.copy")
        assertEquals(
            listOf("${RED}Something went wrong, so nothing was minted. Please tell a server administrator."),
            messagesSentBy(player(), "Gold", "4")
        )
        assertEquals(listOf(Material.GOLD_INGOT to 4), itemsGiven().map { it.type to it.amount })
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `an error before anything is taken is reported to the player`() {
        config()
        every { currencyService.getCurrency(any<CurrencyId>()) } throws IllegalStateException("cache unavailable")
        assertEquals(
            listOf("${RED}Something went wrong, so nothing was minted. Please tell a server administrator."),
            messagesSentBy(player(), "Gold", "4")
        )
        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
    }

    @Test
    fun `a name shared by several currencies asks for the id instead`() {
        config()
        currencyLookupReturns(gold, gold.copy(id = CurrencyId("gold-2")))
        every { currencyService.getCurrenciesByName("Gold") } returns listOf(gold, gold.copy(id = CurrencyId("gold-2")))
        assertEquals(
            listOf("${RED}More than one currency has that name. Use the currency's ID instead: ${gold.id.value}, gold-2"),
            messagesSentBy(player(), "Gold", "4")
        )
        verify(exactly = 0) { currencyService.save(any()) }
    }

    /** #296: with an item cost, the items are taken up front and handed back instead of coins. */
    @Test
    fun `the item cost is handed back and no coins are given when the currency cannot be saved`() {
        config(itemCostEnabled = true)
        currencyLookupReturns(gold)
        factionOwning(gold)
        every { inventory.containsAtLeast(any(), 4) } returns true
        val removed = mutableListOf<ItemStack>()
        every { inventory.removeItem(capture(removed)) } returns hashMapOf()
        every { currencyService.save(any()) } returns saveFailure
        assertEquals(listOf("${RED}Failed to save currency."), messagesSentBy(player(), "Gold", "4"))
        assertEquals(listOf(Material.GOLD_INGOT to 4), removed.map { it.type to it.amount })
        assertEquals(listOf(Material.GOLD_INGOT to 4), itemsGiven().map { it.type to it.amount })
        verify(exactly = 1) { inventory.addItem(*anyVararg()) }
        // Under test a coin stack and a plain stack of the item type look the same, so the refund is
        // told apart from coins by the items being taken before anything is given.
        verifyOrder {
            inventory.removeItem(*anyVararg())
            inventory.addItem(*anyVararg())
        }
    }

    /**
     * #296: the minted total was saved from the snapshot read when the command started, so a mint
     * saved in between left that snapshot's version stale and the save was refused after the coins
     * had been given. The currency is now re-read immediately before it is saved.
     */
    @Test
    fun `a mint saved after the currency was looked up is built on rather than refused`() {
        config()
        factionOwning(gold)
        // The name lookup returns the stale snapshot, while the store holds a newer version.
        var stored = gold.copy(version = 3, amount = 150)
        every { currencyService.getCurrency(any<String>()) } returns gold
        every { currencyService.getCurrency(any<CurrencyId>()) } answers { if (firstArg<String>() == gold.id.value) stored else null }
        every { currencyService.save(any()) } answers {
            val currency = firstArg<Currency>()
            if (currency.version != stored.version) {
                Failure(ServiceFailure(CONFLICT, "Invalid version: ${currency.version}", Exception("Invalid version")))
            } else {
                stored = currency.copy(version = currency.version + 1)
                Success(stored)
            }
        }
        assertEquals(listOf("${GREEN}Minted 5 x Gold."), messagesSentBy(player(), "Gold", "5"))
        assertEquals(155, stored.amount)
        assertEquals(listOf(5), itemsGiven().map(ItemStack::getAmount))
    }

    /** A huge amount with no cost used to create that many coins as item entities, and could overflow the minted total. */
    @Test
    fun `an amount above the most one mint may make is refused before anything is saved`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        val tooMany = (CurrencyMintCommand.MAX_MINT_AMOUNT + 1).toString()
        assertEquals(
            listOf("${RED}At most ${CurrencyMintCommand.MAX_MINT_AMOUNT} coins can be minted at once."),
            messagesSentBy(player(), "Gold", tooMany)
        )
        verify(exactly = 0) { currencyService.save(any()) }
        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
    }

    @Test
    fun `the most one mint may make is allowed`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        val max = CurrencyMintCommand.MAX_MINT_AMOUNT
        assertEquals(listOf("${GREEN}Minted $max x Gold."), messagesSentBy(player(), "Gold", max.toString()))
        assertEquals(gold.amount + max, savedCurrency().amount)
    }

    /** The minted total is an integer column: a mint that would wrap it negative is refused and its cost handed back. */
    @Test
    fun `a mint that would overflow the minted total is refused and the item cost handed back`() {
        config(itemCostEnabled = true)
        val nearlyFull = gold.copy(amount = Int.MAX_VALUE - 2)
        currencyLookupReturns(nearlyFull)
        factionOwning(nearlyFull)
        every { inventory.containsAtLeast(any(), 3) } returns true
        every { inventory.removeItem(*anyVararg()) } returns hashMapOf()
        assertEquals(
            listOf("${RED}No more of this currency can be minted: its minted total would exceed ${Int.MAX_VALUE}."),
            messagesSentBy(player(), "Gold", "3")
        )
        verify(exactly = 0) { currencyService.save(any()) }
        assertEquals(listOf(Material.GOLD_INGOT to 3), itemsGiven().map { it.type to it.amount })
    }

    /** Coins used to be handed over as one stack of the whole amount, larger than the item can stack. */
    @Test
    fun `coins are given in stacks no larger than the item stacks`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        messagesSentBy(player(), "Gold", "150")
        val given = mutableListOf<ItemStack>()
        verify(exactly = 3) { inventory.addItem(capture(given)) }
        assertEquals(listOf(64, 64, 22), given.map(ItemStack::getAmount))
    }

    /** A retirement saved while the mint was being recorded wins: nothing is minted and the cost goes back. */
    @Test
    fun `a currency retired while the mint is recorded is not minted and the item cost is handed back`() {
        config(itemCostEnabled = true)
        currencyLookupReturns(gold)
        factionOwning(gold)
        every { inventory.containsAtLeast(any(), 2) } returns true
        every { inventory.removeItem(*anyVararg()) } returns hashMapOf()
        // The lookup at the start sees it active; by the time the minted total is saved it is retired.
        every { currencyService.reserveMint(any(), any(), any(), any()) } returns CoinLedger.Reservation.INACTIVE
        assertEquals(listOf("${RED}That currency is no longer active."), messagesSentBy(player(), "Gold", "2"))
        assertEquals(listOf(Material.GOLD_INGOT to 2), itemsGiven().map { it.type to it.amount })
    }

    /**
     * #332: the coins and their receipt are given in one main-thread step, in that order, and the
     * mint is settled in the database only afterwards.
     */
    @Test
    fun `the coins are given, then recorded in the player's data, then the mint is settled`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        val order = mutableListOf<String>()
        every { inventory.addItem(*anyVararg()) } answers { order += "give"; hashMapOf() }
        val sync = mockk<com.dansplugins.currencies.listener.CoinpurseSyncListener>(relaxed = true)
        every { plugin.coinpurseSync } returns sync
        every { sync.flush(any()) } answers { order += "flush open coinpurse" }
        val staged = mutableListOf<Pair<String, Int>>()
        every { plugin.coinJournal.stageMint(any(), any(), any(), any()) } answers { order += "receipt"; staged += arg<String>(2) to arg<Int>(3); mockk(relaxed = true) }
        every { plugin.coinJournal.finishMint(any()) } answers { order += "settle" }
        every { currencyService.reserveMint(any(), any(), any(), any()) } answers { order += "reserve"; CoinLedger.Reservation.RESERVED }

        messagesSentBy(player(), "Gold", "3")

        assertEquals(listOf("reserve", "give", "flush open coinpurse", "receipt", "settle"), order)
        assertEquals(listOf("gold" to 3), staged)
    }

    /** The coins are given but no receipt could be recorded: settled anyway, so that a restart cannot credit them a second time. */
    @Test
    fun `a receipt that cannot be recorded settles the mint, so a restart does not credit the coins again`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        every { plugin.coinJournal.stageMint(any(), any(), any(), any()) } throws IllegalStateException("no container")
        val settled = mutableListOf<java.util.UUID>()
        every { plugin.coinJournal.finishMint(any()) } answers { settled += firstArg<java.util.UUID>() }
        every { currencyService.reserveMint(any(), any(), any(), any()) } returns CoinLedger.Reservation.RESERVED
        messagesSentBy(player(), "Gold", "3")
        assertEquals(1, settled.size)
    }

    /** The file is not on disk: left PENDING, so a crash before the next save puts the coins in the coinpurse instead. */
    @Test
    fun `a player file that could not be saved leaves the mint pending`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        every { plugin.coinJournal.stageMint(any(), any(), any(), any()) } throws com.dansplugins.currencies.journal.PlayerDataSaveException("disk full")
        every { currencyService.reserveMint(any(), any(), any(), any()) } returns CoinLedger.Reservation.RESERVED
        val settled = mutableListOf<java.util.UUID>()
        every { plugin.coinJournal.finishMint(any()) } answers { settled += firstArg<java.util.UUID>() }
        messagesSentBy(player(), "Gold", "3")
        assertTrue(settled.isEmpty())
    }

    @Test
    fun `no receipt is written for a mint that was refused`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        every { currencyService.reserveMint(any(), any(), any(), any()) } returns CoinLedger.Reservation.OVERFLOW
        assertEquals(
            listOf("${RED}No more of this currency can be minted: its minted total would exceed ${Int.MAX_VALUE}."),
            messagesSentBy(player(), "Gold", "3")
        )
        verify(exactly = 0) { plugin.coinJournal.stageMint(any(), any(), any(), any()) }
    }

    /** Counted while recorded, so that a disable waits for the save instead of closing the database under it. */
    @Test
    fun `a mint is counted as in flight while it is recorded`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        val inFlight = WritesInFlight()
        every { plugin.mintsInFlight } returns inFlight
        var idleDuringSave = true
        every { currencyService.save(any()) } answers {
            idleDuringSave = inFlight.isIdle
            Success(firstArg())
        }
        messagesSentBy(player(), "Gold", "1")
        assertFalse(idleDuringSave, "the mint was not counted as in flight while it was saved")
        assertTrue(inFlight.isIdle)
    }

    /**
     * Live-tested: a player who disconnected before the item cost was taken had it taken from a
     * Player object whose data was already saved, so the items stayed while the minted total rose.
     */
    @Test
    fun `a player who leaves before the cost is taken loses nothing and nothing is recorded`() {
        config(itemCostEnabled = true)
        currencyLookupReturns(gold)
        factionOwning(gold)
        val sender = player()
        every { sender.isOnline } returns false
        every { inventory.containsAtLeast(any(), 4) } returns true
        messagesSentBy(sender, "Gold", "4")
        verify(exactly = 0) { inventory.removeItem(*anyVararg()) }
        verify(exactly = 0) { currencyService.save(any()) }
        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
    }

    /**
     * Live-tested: a player who disconnected after the items were taken but before the coins were
     * handed over got the coins put into a stale Player object and lost them. They now go into the
     * player's stored coinpurse balance, and the coinpurse cannot open until they have.
     */
    @Test
    fun `coins minted for a player who left after the cost was taken are added to their coinpurse balance`() {
        config(itemCostEnabled = true)
        currencyLookupReturns(gold)
        factionOwning(gold)
        val saves = CoinpurseSaves()
        every { plugin.coinpurseSaves } returns saves
        val sender = player()
        every { sender.isOnline } returnsMany listOf(true, false)
        every { plugin.server.getPlayer(playerUuid) } returns null
        every { inventory.containsAtLeast(any(), 4) } returns true
        every { inventory.removeItem(*anyVararg()) } returns hashMapOf()
        var savingDuringCredit = false
        val credited = mutableListOf<UUID>()
        every { plugin.coinJournal.ledger.creditMintToPurse(capture(credited)) } answers {
            savingDuringCredit = saves.isSaving(playerUuid)
            true
        }

        messagesSentBy(sender, "Gold", "4")

        verify(exactly = 1) { inventory.removeItem(*anyVararg()) }
        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        assertEquals(gold.amount + 4, savedCurrency().amount)
        // The mint's own record is the one credited: the same row the total was reserved with.
        verify(exactly = 1) { currencyService.reserveMint(gold.id, credited.single(), playerUuid.toString(), 4) }
        assertTrue(savingDuringCredit, "the coinpurse could have been opened before the coins were added")
        assertFalse(saves.isSaving(playerUuid))
    }

    @Test
    fun `coins for a player who left and rejoined are given to them as they are now`() {
        config()
        currencyLookupReturns(gold)
        factionOwning(gold)
        val sender = player()
        every { sender.isOnline } returnsMany listOf(true, false)
        val rejoinedInventory = mockk<PlayerInventory>(relaxed = true) { every { addItem(*anyVararg()) } returns hashMapOf() }
        val rejoined = mockk<Player>(relaxed = true) {
            every { isOnline } returns true
            every { inventory } returns rejoinedInventory
        }
        every { plugin.server.getPlayer(playerUuid) } returns rejoined

        messagesSentBy(sender, "Gold", "3")

        verify(exactly = 1) { rejoinedInventory.addItem(*anyVararg()) }
        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        verify { rejoined.sendMessage("${GREEN}Minted 3 x Gold.") }
    }

    @Test
    fun `the item cost of a failed mint for a player who left is dropped where they were and logged`() {
        config(itemCostEnabled = true)
        currencyLookupReturns(gold)
        factionOwning(gold)
        val sender = player()
        every { sender.isOnline } returnsMany listOf(true, false)
        every { plugin.server.getPlayer(playerUuid) } returns null
        val world = mockk<World>(relaxed = true)
        val location = mockk<Location>(relaxed = true) { every { this@mockk.world } returns world }
        every { sender.location } returns location
        every { inventory.containsAtLeast(any(), 4) } returns true
        every { inventory.removeItem(*anyVararg()) } returns hashMapOf()
        every { currencyService.save(any()) } returns saveFailure
        val balanceService = plugin.services.balanceService

        messagesSentBy(sender, "Gold", "4")

        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        val dropped = mutableListOf<ItemStack>()
        verify { world.dropItem(location, capture(dropped)) }
        assertEquals(listOf(Material.GOLD_INGOT to 4), dropped.map { it.type to it.amount })
        verify { plugin.logger.severe(match<String> { "left before the item cost" in it }) }
        verify(exactly = 0) { balanceService.save(any()) }
    }

    /** #225: a zero or negative amount credited power back and lowered the minted total. */
    @Test
    fun `a negative amount is rejected before anything is saved`() {
        config(powerCostEnabled = true, powerCost = 2.0)
        currencyLookupReturns(gold)
        factionOwning(gold)
        assertEquals(listOf("${RED}The amount must be at least 1."), messagesSentBy(player(), "Gold", "-5"))
        verify(exactly = 0) { playerService.save(any()) }
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `a zero amount is rejected before anything is saved`() {
        config(powerCostEnabled = true, powerCost = 2.0)
        currencyLookupReturns(gold)
        factionOwning(gold)
        assertEquals(listOf("${RED}The amount must be at least 1."), messagesSentBy(player(), "Gold", "0"))
        verify(exactly = 0) { playerService.save(any()) }
        verify(exactly = 0) { currencyService.save(any()) }
    }

    @Test
    fun `every currency is offered by tab completion`() {
        every { currencyService.currencies } returns listOf(gold, shinyGold, silver)
        assertEquals(
            listOf("Gold", "Shiny Gold", "Silver"),
            mintCommand.onTabComplete(mockk(relaxed = true), bukkitCommand, "mint", emptyArray())
        )
    }

    @Test
    fun `tab completion filters currencies by the partial argument`() {
        every { currencyService.currencies } returns listOf(gold, shinyGold, silver)
        assertEquals(
            listOf("Shiny Gold", "Silver"),
            mintCommand.onTabComplete(mockk(relaxed = true), bukkitCommand, "mint", arrayOf("s"))
        )
        assertEquals(
            emptyList<String>(),
            mintCommand.onTabComplete(mockk(relaxed = true), bukkitCommand, "mint", arrayOf("Gold", "1"))
        )
    }
}
