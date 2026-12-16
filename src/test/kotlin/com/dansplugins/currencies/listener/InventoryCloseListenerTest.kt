package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.balance.Balance
import com.dansplugins.currencies.coinpurse.CoinpurseInventoryHolder
import com.dansplugins.currencies.coinpurse.CoinpurseSaves
import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.factionsystem.faction.MfFactionId
import com.dansplugins.factionsystem.failure.ServiceFailure
import com.dansplugins.factionsystem.failure.ServiceFailureType.CONFLICT
import com.dansplugins.factionsystem.failure.ServiceFailureType.GENERAL
import com.dansplugins.factionsystem.player.MfPlayerId
import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.ChatColor.RED
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.HumanEntity
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.logging.Level.SEVERE
import java.util.logging.Level.WARNING

class InventoryCloseListenerTest {

    private val goldItem = mockk<ItemStack>(relaxed = true)
    private val silverItem = mockk<ItemStack>(relaxed = true)
    private val gold = Currency(id = CurrencyId("gold"), factionId = MfFactionId("faction"), name = "Gold", item = goldItem)
    private val silver = Currency(id = CurrencyId("silver"), factionId = MfFactionId("faction"), name = "Silver", item = silverItem)

    private val plugin = mockk<Currencies>(relaxed = true) {
        every { name } returns "currencies"
    }
    private val currencyService = plugin.services.currencyService
    private val balanceService = plugin.services.balanceService
    private val listener = InventoryCloseListener(plugin)

    private val world = mockk<World>(relaxed = true)
    private val location = mockk<Location>(relaxed = true)
    private val playerUuid = UUID.randomUUID()
    private val playerId = MfPlayerId(playerUuid.toString())
    private val player = mockk<Player>(relaxed = true) {
        every { uniqueId } returns playerUuid
        every { world } returns this@InventoryCloseListenerTest.world
        every { location } returns this@InventoryCloseListenerTest.location
    }

    private val savedBalances = mutableListOf<Balance>()
    private val coinpurseSaves = CoinpurseSaves()

    /**
     * Balances are saved on the scheduler's async thread and leftover items are dropped back on the
     * main thread, so every scheduled task is run as soon as it is scheduled rather than only
     * asserting that it was.
     */
    @BeforeEach
    fun runScheduledTasksInline() {
        every { plugin.isEnabled } returns true
        every { plugin.coinpurseSaves } returns coinpurseSaves
        every { plugin.server.getPlayer(playerUuid) } answers { if (player.isOnline) player else null }
        every { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) } answers {
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }
        every { plugin.server.scheduler.runTask(plugin, any<Runnable>()) } answers {
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }
        every { currencyService.currencies } returns listOf(gold, silver)
        every { balanceService.getBalance(any(), any()) } returns null
        every { balanceService.save(capture(savedBalances)) } answers { Success(firstArg()) }
    }

    private fun coin(currencyItem: ItemStack, amount: Int) = mockk<ItemStack>(relaxed = true) {
        every { this@mockk.amount } returns amount
        every { currencyItem.isSimilar(this@mockk) } returns true
        every { clone() } returns this@mockk
    }

    private fun close(holder: InventoryHolder?, contents: List<ItemStack?>, closer: HumanEntity = player) {
        val inventory = mockk<Inventory>(relaxed = true) {
            every { this@mockk.holder } returns holder
            every { this@mockk.contents } returns contents.toTypedArray()
        }
        val event = mockk<InventoryCloseEvent>(relaxed = true) {
            every { this@mockk.inventory } returns inventory
            every { this@mockk.player } returns closer
        }
        listener.onInventoryClose(event)
    }

    private fun coinpurse() = mockk<CoinpurseInventoryHolder>(relaxed = true)

    @Test
    fun `closing an inventory that is not a coinpurse saves nothing`() {
        close(mockk<InventoryHolder>(relaxed = true), listOf(coin(goldItem, 5)))
        verify(exactly = 0) { balanceService.save(any()) }
        verify(exactly = 0) { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) }
    }

    @Test
    fun `a coinpurse closed by a non-player saves nothing`() {
        close(coinpurse(), listOf(coin(goldItem, 5)), closer = mockk<HumanEntity>(relaxed = true))
        verify(exactly = 0) { balanceService.save(any()) }
    }

    @Test
    fun `each currency's balance is the sum of its stacks in the coinpurse`() {
        close(coinpurse(), listOf(coin(goldItem, 64), null, coin(goldItem, 6), coin(silverItem, 3)))
        assertEquals(
            listOf(
                Balance(playerId, gold.id, balance = 70),
                Balance(playerId, silver.id, balance = 3)
            ),
            savedBalances
        )
    }

    @Test
    fun `a currency absent from the coinpurse is saved with a zero balance`() {
        close(coinpurse(), listOf(coin(goldItem, 12)))
        assertEquals(
            listOf(
                Balance(playerId, gold.id, balance = 12),
                Balance(playerId, silver.id, balance = 0)
            ),
            savedBalances
        )
    }

    @Test
    fun `an existing balance is updated in place, keeping its version`() {
        every { balanceService.getBalance(playerId, gold.id) } returns Balance(playerId, gold.id, version = 4, balance = 100)
        close(coinpurse(), listOf(coin(goldItem, 30)))
        assertEquals(Balance(playerId, gold.id, version = 4, balance = 30), savedBalances.first())
    }

    @Test
    fun `items that are not a currency are dropped at the player's location`() {
        val dirt = mockk<ItemStack>(relaxed = true) {
            every { amount } returns 16
            every { clone() } returns this
        }
        close(coinpurse(), listOf(coin(goldItem, 2), dirt))
        verify(exactly = 1) { world.dropItem(location, dirt) }
        assertEquals(
            listOf(
                Balance(playerId, gold.id, balance = 2),
                Balance(playerId, silver.id, balance = 0)
            ),
            savedBalances
        )
    }

    @Test
    fun `a failed save is reported to the player and the remaining currencies are still saved`() {
        every { balanceService.save(match { it.currencyId == gold.id }) } returns
            Failure(ServiceFailure(GENERAL, "database unavailable", RuntimeException("database unavailable")))
        val messages = mutableListOf<String>()
        every { player.sendMessage(capture(messages)) } returns Unit
        close(coinpurse(), listOf(coin(goldItem, 1), coin(silverItem, 2)))
        assertEquals(listOf("${RED}Failed to save balance for Gold: database unavailable"), messages)
        verify(exactly = 1) { balanceService.save(Balance(playerId, silver.id, balance = 2)) }
    }

    /**
     * The coinpurse holds the whole balance, so a save refused because the stored version moved on
     * is written again over the newer version rather than the coins in it being lost.
     */
    @Test
    fun `a save refused as a conflict is retried over the latest version and the coins are kept`() {
        every { balanceService.getBalance(playerId, gold.id) } returnsMany listOf(
            Balance(playerId, gold.id, version = 1, balance = 9),
            Balance(playerId, gold.id, version = 2, balance = 9)
        )
        every { balanceService.save(match { it.currencyId == gold.id && it.version == 1 }) } returns
            Failure(ServiceFailure(CONFLICT, "Invalid version: 1", RuntimeException("Invalid version: 1")))
        every { balanceService.save(match { it.currencyId == gold.id && it.version == 2 }) } answers { Success(firstArg()) }
        val messages = mutableListOf<String>()
        every { player.sendMessage(capture(messages)) } returns Unit

        close(coinpurse(), listOf(coin(goldItem, 3)))

        assertEquals(emptyList<String>(), messages)
        verify(exactly = 1) { balanceService.save(Balance(playerId, gold.id, version = 2, balance = 3)) }
    }

    @Test
    fun `a save that keeps conflicting is given up after a few attempts and the lost coins are logged`() {
        every { balanceService.getBalance(playerId, gold.id) } returns Balance(playerId, gold.id, version = 1, balance = 9)
        val conflict = RuntimeException("Invalid version: 1")
        every { balanceService.save(match { it.currencyId == gold.id }) } returns
            Failure(ServiceFailure(CONFLICT, "Invalid version: 1", conflict))
        val logged = mutableListOf<String>()
        every { plugin.logger.log(SEVERE, capture(logged), any<Throwable>()) } returns Unit

        close(coinpurse(), listOf(coin(goldItem, 3)))

        verify(exactly = 3) { balanceService.save(match { it.currencyId == gold.id }) }
        assertTrue(logged.single().contains("held 3 Gold (gold), which were not saved"), logged.single())
        assertTrue(logged.single().contains(playerUuid.toString()), logged.single())
    }

    @Test
    fun `a failure other than a conflict is not retried`() {
        every { balanceService.save(match { it.currencyId == gold.id }) } returns
            Failure(ServiceFailure(GENERAL, "database unavailable", RuntimeException("database unavailable")))

        close(coinpurse(), listOf(coin(goldItem, 1)))

        verify(exactly = 1) { balanceService.save(match { it.currencyId == gold.id }) }
    }

    @Test
    fun `the player is marked as saving until the balances are saved`() {
        var savingDuringSave = false
        every { balanceService.save(any()) } answers {
            savingDuringSave = coinpurseSaves.isSaving(playerUuid)
            Success(firstArg())
        }
        var savingAfterClose = false
        every { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) } answers {
            savingAfterClose = coinpurseSaves.isSaving(playerUuid)
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }
        close(coinpurse(), listOf(coin(goldItem, 1)))
        assertTrue(savingAfterClose, "the save was not marked as pending when the coinpurse closed")
        assertTrue(savingDuringSave, "the save was not marked as pending while balances were saved")
        assertFalse(coinpurseSaves.isSaving(playerUuid))
    }

    /** An exception used to escape the task as a bare stack trace, and stopped every later currency being saved. */
    @Test
    fun `an exception for one currency is reported and logged and the others are still saved`() {
        val error = IllegalStateException("database unavailable")
        every { balanceService.getBalance(playerId, gold.id) } throws error
        val messages = mutableListOf<String>()
        every { player.sendMessage(capture(messages)) } returns Unit
        close(coinpurse(), listOf(coin(goldItem, 1), coin(silverItem, 2)))
        assertEquals(listOf("${RED}Failed to save balance for Gold: database unavailable"), messages)
        verify { plugin.logger.log(SEVERE, any<String>(), error) }
        verify(exactly = 1) { balanceService.save(Balance(playerId, silver.id, balance = 2)) }
        assertFalse(coinpurseSaves.isSaving(playerUuid))
    }

    @Test
    fun `an exception before any balance is saved is reported and the pending save is cleared`() {
        val error = IllegalStateException("cache unavailable")
        every { currencyService.currencies } throws error
        val messages = mutableListOf<String>()
        every { player.sendMessage(capture(messages)) } returns Unit
        close(coinpurse(), listOf(coin(goldItem, 1)))
        assertEquals(listOf("${RED}Failed to save your coinpurse. The error has been logged for the server staff."), messages)
        verify { plugin.logger.log(SEVERE, any<String>(), error) }
        assertFalse(coinpurseSaves.isSaving(playerUuid))
    }

    /**
     * Live-tested: coins put into a coinpurse were committed to the database on close while the
     * inventory reached disk only at the next player-data save, so a crash in between gave them
     * back. The player's data is now written right after the balances are committed.
     */
    @Test
    fun `the player's data is saved on the main thread after the balances are committed`() {
        every { player.isOnline } returns true
        val order = mutableListOf<String>()
        every { balanceService.save(any()) } answers { order += "balance"; Success(firstArg()) }
        every { player.saveData() } answers { order += "playerdata" }

        close(coinpurse(), listOf(coin(goldItem, 7)))

        assertEquals(listOf("balance", "balance", "playerdata"), order)
    }

    @Test
    fun `the player's data is not saved for a player who has left, whose data was saved on quit`() {
        every { player.isOnline } returns false

        close(coinpurse(), listOf(coin(goldItem, 7)))

        verify(exactly = 0) { player.saveData() }
    }

    @Test
    fun `the player's data is not saved from a stale Player after the player rejoined`() {
        every { player.isOnline } returns true
        every { plugin.server.getPlayer(playerUuid) } returns mockk<Player>(relaxed = true)

        close(coinpurse(), listOf(coin(goldItem, 7)))

        verify(exactly = 0) { player.saveData() }
    }

    @Test
    fun `a failure to save the player's data is logged and does not undo the balance`() {
        every { player.isOnline } returns true
        every { player.saveData() } throws IllegalStateException("disk full")

        close(coinpurse(), listOf(coin(goldItem, 7)))

        assertEquals(Balance(playerId, gold.id, balance = 7), savedBalances.first())
        verify { plugin.logger.log(WARNING, any<String>(), any<IllegalStateException>()) }
    }

    /**
     * Live-tested: at shutdown Bukkit no longer passes this listener the close event, so
     * Currencies.onDisable reads each open coinpurse and saves it through saveNow, in place.
     */
    @Test
    fun `saveNow saves the given coinpurse contents in place and clears the pending save`() {
        val dirt = mockk<ItemStack>(relaxed = true) {
            every { amount } returns 1
            every { clone() } returns this
        }

        listener.saveNow(player, listOf(coin(goldItem, 3), coin(silverItem, 1), dirt))

        verify(exactly = 0) { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) }
        verify(exactly = 0) { plugin.server.scheduler.runTask(plugin, any<Runnable>()) }
        verify(exactly = 1) { world.dropItem(location, dirt) }
        assertEquals(
            setOf(Balance(playerId, gold.id, balance = 3), Balance(playerId, silver.id, balance = 1)),
            savedBalances.toSet()
        )
        assertFalse(coinpurseSaves.isSaving(playerUuid))
    }

    /** While the plugin disables (when open coinpurses are closed) no task can be scheduled, so the save happens in place. */
    @Test
    fun `a coinpurse closed while the plugin is disabling is saved without scheduling a task`() {
        every { plugin.isEnabled } returns false
        val dirt = mockk<ItemStack>(relaxed = true) {
            every { amount } returns 1
            every { clone() } returns this
        }
        close(coinpurse(), listOf(coin(goldItem, 7), dirt))
        verify(exactly = 0) { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) }
        verify(exactly = 0) { plugin.server.scheduler.runTask(plugin, any<Runnable>()) }
        verify(exactly = 1) { world.dropItem(location, dirt) }
        assertEquals(Balance(playerId, gold.id, balance = 7), savedBalances.first())
    }

    @Test
    fun `the saved contents are copies taken when the coinpurse closed`() {
        val live = mockk<ItemStack>(relaxed = true)
        val copy = coin(goldItem, 9)
        every { live.clone() } returns copy
        close(coinpurse(), listOf(live))
        verify { live.clone() }
        assertEquals(Balance(playerId, gold.id, balance = 9), savedBalances.first())
    }

    @Test
    fun `saveOpen saves an open coinpurse's contents and the player's data without dropping anything`() {
        val dirt = mockk<ItemStack>(relaxed = true) {
            every { amount } returns 1
            every { clone() } returns this
        }
        every { player.isOnline } returns true

        listener.saveOpen(player, listOf(coin(goldItem, 6), dirt))

        verify(exactly = 0) { world.dropItem(any(), any()) }
        assertEquals(
            listOf(Balance(playerId, gold.id, balance = 6), Balance(playerId, silver.id, balance = 0)),
            savedBalances
        )
        verify(exactly = 1) { player.saveData() }
        assertFalse(coinpurseSaves.isSaving(playerUuid))
    }

    /**
     * A save of the open coinpurse and the save when it closes run on async threads and may land in
     * either order. Each writes a total, so an older snapshot landing last would put back coins the
     * player had since taken out.
     */
    @Test
    fun `an older snapshot that lands after a newer one is not written`() {
        val asyncTasks = mutableListOf<Runnable>()
        every { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) } answers {
            asyncTasks += secondArg<Runnable>()
            mockk(relaxed = true)
        }

        listener.saveOpen(player, listOf(coin(goldItem, 10)))
        close(coinpurse(), listOf(coin(goldItem, 4)))
        assertTrue(coinpurseSaves.isSaving(playerUuid))

        asyncTasks[1].run() // the close, taken last, lands first
        asyncTasks[0].run()

        assertEquals(
            listOf(Balance(playerId, gold.id, balance = 4), Balance(playerId, silver.id, balance = 0)),
            savedBalances
        )
        assertFalse(coinpurseSaves.isSaving(playerUuid))
    }

    @Test
    fun `a failing save of the open coinpurse tells the player once until it closes`() {
        every { balanceService.save(match { it.currencyId == gold.id }) } returns
            Failure(ServiceFailure(GENERAL, "database unavailable", RuntimeException("database unavailable")))
        val messages = mutableListOf<String>()
        every { player.sendMessage(capture(messages)) } returns Unit
        every { player.isOnline } returns true

        listener.saveOpen(player, listOf(coin(goldItem, 1)))
        listener.saveOpen(player, listOf(coin(goldItem, 2)))
        listener.saveOpen(player, listOf(coin(goldItem, 3)))
        assertEquals(listOf("${RED}Failed to save balance for Gold: database unavailable"), messages)

        // The close save always tells the player, and a coinpurse opened later is told again.
        close(coinpurse(), listOf(coin(goldItem, 4)))
        assertEquals(2, messages.size)
        listener.saveOpen(player, listOf(coin(goldItem, 5)))
        assertEquals(3, messages.size)
    }
}
