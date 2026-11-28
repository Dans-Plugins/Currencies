package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.coinpurse.CoinpurseInventoryHolder
import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.item.mockCoinItem
import com.dansplugins.currencies.item.mockPlainItem
import com.dansplugins.factionsystem.faction.MfFactionId
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.ChatColor.RED
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.ClickType.LEFT
import org.bukkit.event.inventory.ClickType.NUMBER_KEY
import org.bukkit.event.inventory.ClickType.SHIFT_LEFT
import org.bukkit.event.inventory.ClickType.SWAP_OFFHAND
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryAction.CLONE_STACK
import org.bukkit.event.inventory.InventoryAction.NOTHING
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Non-coins kept out of the coinpurse, and creative copies of coins refused. */
class CoinpurseGuardTest {

    private val gold = Currency(id = CurrencyId("gold-id"), factionId = MfFactionId("faction"), name = "Gold", item = mockCoinItem("gold-id", displayName = "Gold"))

    private val plugin = mockk<Currencies>(relaxed = true)
    private val currencyService = plugin.services.currencyService
    private val clickListener = InventoryClickListener(plugin)
    private val dragListener = InventoryDragListener(plugin)

    private val playerInventory = mockk<PlayerInventory>(relaxed = true) {
        every { type } returns InventoryType.PLAYER
    }
    private val player = mockk<Player>(relaxed = true) {
        every { inventory } returns playerInventory
    }
    private val coinpurse = mockk<Inventory>(relaxed = true) {
        every { type } returns InventoryType.CHEST
        every { holder } returns mockk<CoinpurseInventoryHolder>()
        every { size } returns 54
    }

    private val message = "${RED}Only currencies can be kept in a coinpurse."

    @BeforeEach
    fun setUp() {
        every { currencyService.currencies } returns listOf(gold)
    }

    private fun coin(amount: Int = 1) = mockCoinItem("gold-id", displayName = "Gold", amount = amount)
    private fun stone() = mockPlainItem(Material.STONE)

    private fun click(
        top: Inventory = coinpurse,
        clickedInventory: Inventory? = top,
        current: ItemStack? = null,
        cursor: ItemStack? = null,
        clickType: ClickType = LEFT,
        hotbarButton: Int = -1,
        action: InventoryAction = NOTHING
    ): InventoryClickEvent {
        val event = mockk<InventoryClickEvent>(relaxed = true) {
            every { inventory } returns top
            every { this@mockk.clickedInventory } returns clickedInventory
            every { currentItem } returns current
            every { this@mockk.cursor } returns cursor
            every { click } returns clickType
            every { this@mockk.hotbarButton } returns hotbarButton
            every { this@mockk.action } returns action
            every { whoClicked } returns player
        }
        clickListener.onInventoryClick(event)
        return event
    }

    @Test
    fun `a non-coin on the cursor cannot be put into the coinpurse`() {
        val event = click(cursor = stone())
        verify(exactly = 1) { event.isCancelled = true }
        verify(exactly = 1) { player.sendMessage(message) }
    }

    @Test
    fun `a non-coin on the cursor cannot be swapped with a coin in the coinpurse`() {
        val event = click(current = coin(), cursor = stone())
        verify(exactly = 1) { event.isCancelled = true }
    }

    @Test
    fun `a coin on the cursor can be put into the coinpurse`() {
        val event = click(cursor = coin())
        verify(exactly = 0) { event.isCancelled = any() }
    }

    @Test
    fun `a coin renamed since it was minted can still be put into the coinpurse`() {
        val event = click(cursor = mockCoinItem("gold-id", displayName = "Old Name"))
        verify(exactly = 0) { event.isCancelled = any() }
    }

    @Test
    fun `an item named like the coin but without its currency ID cannot be put into the coinpurse`() {
        val event = click(cursor = mockCoinItem(null, displayName = "Gold"))
        verify(exactly = 1) { event.isCancelled = true }
    }

    @Test
    fun `taking a coin out of the coinpurse with an empty cursor is allowed`() {
        val event = click(current = coin(), cursor = mockPlainItem(Material.AIR, amount = 0))
        verify(exactly = 0) { event.isCancelled = any() }
    }

    @Test
    fun `a non-coin cannot be swapped into the coinpurse from the hotbar`() {
        every { playerInventory.getItem(2) } returns stone()
        val event = click(clickType = NUMBER_KEY, hotbarButton = 2)
        verify(exactly = 1) { event.isCancelled = true }
    }

    @Test
    fun `a coin can be swapped into the coinpurse from the hotbar`() {
        every { playerInventory.getItem(2) } returns coin()
        val event = click(clickType = NUMBER_KEY, hotbarButton = 2)
        verify(exactly = 0) { event.isCancelled = any() }
    }

    @Test
    fun `a non-coin cannot be swapped into the coinpurse from the off hand`() {
        every { playerInventory.itemInOffHand } returns stone()
        val event = click(clickType = SWAP_OFFHAND)
        verify(exactly = 1) { event.isCancelled = true }
    }

    @Test
    fun `a non-coin cannot be shift-clicked from the player's inventory into the coinpurse`() {
        val event = click(clickedInventory = playerInventory, current = stone(), clickType = SHIFT_LEFT)
        verify(exactly = 1) { event.isCancelled = true }
    }

    @Test
    fun `a coin can be shift-clicked from the player's inventory into the coinpurse`() {
        val event = click(clickedInventory = playerInventory, current = coin(), clickType = SHIFT_LEFT)
        verify(exactly = 0) { event.isCancelled = any() }
    }

    @Test
    fun `moving a non-coin about in the player's own inventory below the coinpurse is allowed`() {
        val event = click(clickedInventory = playerInventory, current = stone(), cursor = stone())
        verify(exactly = 0) { event.isCancelled = any() }
    }

    @Test
    fun `a creative copy of a coin is refused`() {
        val event = click(current = coin(64), action = CLONE_STACK)
        verify(exactly = 1) { event.isCancelled = true }
        verify(exactly = 1) { player.sendMessage("${RED}You cannot copy a currency.") }
    }

    @Test
    fun `a creative copy of a coin in any other inventory is refused too`() {
        val chest = mockk<Inventory>(relaxed = true) { every { type } returns InventoryType.CHEST }
        val event = click(top = chest, current = coin(), action = CLONE_STACK)
        verify(exactly = 1) { event.isCancelled = true }
    }

    @Test
    fun `a creative copy of a non-coin is allowed`() {
        val event = click(current = stone(), action = CLONE_STACK)
        verify(exactly = 0) { event.isCancelled = any() }
    }

    @Test
    fun `a non-coin on the cursor can be put into an ordinary chest`() {
        val chest = mockk<Inventory>(relaxed = true) {
            every { type } returns InventoryType.CHEST
            every { holder } returns null
        }
        val event = click(top = chest, cursor = stone())
        verify(exactly = 0) { event.isCancelled = any() }
    }

    private fun drag(dragged: ItemStack, rawSlots: Set<Int>): InventoryDragEvent {
        val event = mockk<InventoryDragEvent>(relaxed = true) {
            every { inventory } returns coinpurse
            every { oldCursor } returns dragged
            every { this@mockk.rawSlots } returns rawSlots
            every { whoClicked } returns player
        }
        dragListener.onInventoryDrag(event)
        return event
    }

    @Test
    fun `a non-coin cannot be dragged across coinpurse slots`() {
        val event = drag(stone(), setOf(3, 60))
        verify(exactly = 1) { event.isCancelled = true }
        verify(exactly = 1) { player.sendMessage(message) }
    }

    @Test
    fun `a coin can be dragged across coinpurse slots`() {
        val event = drag(coin(), setOf(3, 4))
        verify(exactly = 0) { event.isCancelled = any() }
    }

    @Test
    fun `a non-coin dragged only across the player's inventory below the coinpurse is allowed`() {
        val event = drag(stone(), setOf(60, 61))
        verify(exactly = 0) { event.isCancelled = any() }
    }
}
