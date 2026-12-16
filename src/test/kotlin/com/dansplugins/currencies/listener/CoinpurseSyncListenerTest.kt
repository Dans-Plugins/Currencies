package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.coinpurse.CoinpurseInventoryHolder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Material
import org.bukkit.entity.HumanEntity
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

class CoinpurseSyncListenerTest {

    private val plugin = mockk<Currencies>(relaxed = true)
    private val closeListener = mockk<InventoryCloseListener>(relaxed = true)
    private val listener = CoinpurseSyncListener(plugin, closeListener)

    private val holder = mockk<CoinpurseInventoryHolder>(relaxed = true)
    private val coins = mockk<ItemStack>(relaxed = true)
    private val coinsCopy = mockk<ItemStack>(relaxed = true)
    private val coinpurse = mockk<Inventory>(relaxed = true) {
        every { this@mockk.holder } returns this@CoinpurseSyncListenerTest.holder
        every { contents } returns arrayOf(coins, null)
    }

    /** The inventory currently open in the player's view, read by topInventoryOf. */
    private var openTop: Inventory = coinpurse
    private val view = mockk<InventoryView>(relaxed = true) {
        every { topInventory } answers { openTop }
    }
    private val player = mockk<Player>(relaxed = true) {
        every { uniqueId } returns UUID.randomUUID()
        every { isOnline } returns true
        every { openInventory } returns view
    }

    private val delayed = mutableListOf<Runnable>()

    @BeforeEach
    fun captureDelayedTasks() {
        every { coins.clone() } returns coinsCopy
        every { plugin.server.getPlayer(player.uniqueId) } returns player
        every { player.itemOnCursor } returns mockk(relaxed = true) { every { type } returns Material.AIR }
        every { plugin.server.scheduler.runTaskLater(plugin, any<Runnable>(), any<Long>()) } answers {
            delayed += secondArg<Runnable>()
            mockk(relaxed = true)
        }
    }

    private fun click(inventory: Inventory = coinpurse, who: HumanEntity = player) {
        listener.onInventoryClick(mockk<InventoryClickEvent>(relaxed = true) {
            every { this@mockk.inventory } returns inventory
            every { whoClicked } returns who
        })
    }

    private fun drag(inventory: Inventory = coinpurse) {
        listener.onInventoryDrag(mockk<InventoryDragEvent>(relaxed = true) {
            every { this@mockk.inventory } returns inventory
            every { whoClicked } returns player
        })
    }

    @Test
    fun `a change in an open coinpurse saves its contents a second later`() {
        click()
        verify(exactly = 1) { plugin.server.scheduler.runTaskLater(plugin, any<Runnable>(), CoinpurseSyncListener.DELAY_TICKS) }
        verify(exactly = 0) { closeListener.saveOpen(any(), any()) }

        delayed.single().run()

        verify(exactly = 1) { closeListener.saveOpen(player, listOf(coinsCopy)) }
    }

    @Test
    fun `coins held on the cursor are saved as still in the coinpurse`() {
        val held = mockk<ItemStack>(relaxed = true)
        val heldCopy = mockk<ItemStack>(relaxed = true)
        every { held.type } returns Material.GOLD_NUGGET
        every { held.amount } returns 3
        every { held.clone() } returns heldCopy
        every { player.itemOnCursor } returns held

        click()
        delayed.single().run()

        verify(exactly = 1) { closeListener.saveOpen(player, listOf(coinsCopy, heldCopy)) }
    }

    @Test
    fun `an empty cursor adds nothing to the save`() {
        every { player.itemOnCursor } returns mockk(relaxed = true) { every { type } returns Material.AIR }

        click()
        delayed.single().run()

        verify(exactly = 1) { closeListener.saveOpen(player, listOf(coinsCopy)) }
    }

    @Test
    fun `a drag in an open coinpurse saves it too`() {
        drag()
        delayed.single().run()
        verify(exactly = 1) { closeListener.saveOpen(player, any()) }
    }

    @Test
    fun `changes before the save runs are saved together`() {
        click()
        click()
        drag()
        assertEquals(1, delayed.size)
        delayed.single().run()
        verify(exactly = 1) { closeListener.saveOpen(player, any()) }

        click()
        assertEquals(2, delayed.size)
    }

    @Test
    fun `a coinpurse closed before the save runs is left to the close save`() {
        click()
        openTop = mockk(relaxed = true)
        delayed.single().run()
        verify(exactly = 0) { closeListener.saveOpen(any(), any()) }
    }

    @Test
    fun `a coinpurse reopened before the save runs is saved, including clicks batched into it`() {
        click()
        val reopened = mockk<Inventory>(relaxed = true) {
            every { this@mockk.holder } returns mockk<CoinpurseInventoryHolder>(relaxed = true)
        }
        openTop = reopened
        // A click in the reopened coinpurse is batched into the save already scheduled.
        click(reopened)
        delayed.single().run()
        verify(exactly = 1) { closeListener.saveOpen(player, any()) }
    }

    @Test
    fun `nothing is saved for a player who left before the save runs`() {
        click()
        every { player.isOnline } returns false
        every { plugin.server.getPlayer(player.uniqueId) } returns null
        delayed.single().run()
        verify(exactly = 0) { closeListener.saveOpen(any(), any()) }
    }

    @Test
    fun `nothing is saved for a player who left and rejoined before the save runs`() {
        click()
        // The rejoined player is a new Player object; the old one's coinpurse was saved on close.
        every { plugin.server.getPlayer(player.uniqueId) } returns mockk<Player>(relaxed = true)
        delayed.single().run()
        verify(exactly = 0) { closeListener.saveOpen(any(), any()) }
    }

    @Test
    fun `clicks in other inventories are ignored`() {
        click(mockk(relaxed = true) { every { holder } returns mockk<InventoryHolder>(relaxed = true) })
        assertEquals(0, delayed.size)
    }

    @Test
    fun `clicks by a non-player are ignored`() {
        click(who = mockk<HumanEntity>(relaxed = true))
        assertEquals(0, delayed.size)
    }

    @Test
    fun `a failed schedule propagates and does not leave the player scheduled`() {
        every { plugin.server.scheduler.runTaskLater(plugin, any<Runnable>(), any<Long>()) } throws
            IllegalStateException("scheduler down") andThenAnswer {
            delayed += secondArg<Runnable>()
            mockk(relaxed = true)
        }

        assertThrows(IllegalStateException::class.java) { click() }
        assertEquals(0, delayed.size)

        // The failed attempt must not block later changes from scheduling a save.
        click()
        assertEquals(1, delayed.size)
        delayed.single().run()
        verify(exactly = 1) { closeListener.saveOpen(player, any()) }
    }

    @Test
    fun `both handlers run at MONITOR and skip cancelled events`() {
        // A cancelled click moved no coins, so there is nothing to save. MONITOR runs after every
        // other plugin, so the handler sees the final outcome of the event, not an intermediate one.
        val handlers = listOf(
            CoinpurseSyncListener::class.java.getMethod("onInventoryClick", InventoryClickEvent::class.java),
            CoinpurseSyncListener::class.java.getMethod("onInventoryDrag", InventoryDragEvent::class.java)
        )
        for (method in handlers) {
            val annotation = method.getAnnotation(EventHandler::class.java)
            assertNotNull(annotation, "${method.name} must be an @EventHandler")
            assertEquals(EventPriority.MONITOR, annotation.priority, method.name)
            assertTrue(annotation.ignoreCancelled, "${method.name} must ignore cancelled events")
        }
    }
}
