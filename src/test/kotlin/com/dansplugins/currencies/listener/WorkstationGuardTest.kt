package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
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
import org.bukkit.event.inventory.ClickType.LEFT
import org.bukkit.event.inventory.InventoryAction.PLACE_ALL
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryMoveItemEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/** Coins kept out of the blocks that consume, transform or copy them. */
class WorkstationGuardTest {

    private val gold = Currency(id = CurrencyId("gold-id"), factionId = MfFactionId("faction"), name = "Gold", item = mockCoinItem("gold-id", displayName = "Gold"))

    private val plugin = mockk<Currencies>(relaxed = true)
    private val currencyService = plugin.services.currencyService
    private val player = mockk<Player>(relaxed = true)

    @BeforeEach
    fun setUp() {
        every { currencyService.currencies } returns listOf(gold)
        every { plugin.config.getBoolean("currencies.disallowWorkstations") } returns true
    }

    private fun coin() = mockCoinItem("gold-id", displayName = "Renamed Gold")

    private fun inventoryOf(type: InventoryType) = mockk<Inventory>(relaxed = true) {
        every { this@mockk.type } returns type
        every { size } returns 3
    }

    private fun click(type: InventoryType, cursor: ItemStack?): InventoryClickEvent {
        val top = inventoryOf(type)
        val event = mockk<InventoryClickEvent>(relaxed = true) {
            every { inventory } returns top
            every { clickedInventory } returns top
            every { currentItem } returns null
            every { this@mockk.cursor } returns cursor
            every { click } returns LEFT
            every { action } returns PLACE_ALL
            every { hotbarButton } returns -1
            every { whoClicked } returns player
        }
        InventoryClickListener(plugin).onInventoryClick(event)
        return event
    }

    @ParameterizedTest
    @EnumSource(value = InventoryType::class, names = ["SMITHING", "STONECUTTER", "LOOM", "CARTOGRAPHY", "GRINDSTONE", "ENCHANTING", "BREWING", "BEACON", "MERCHANT"])
    fun `a coin cannot be put into a block that consumes, transforms or copies it`(type: InventoryType) {
        val event = click(type, coin())
        verify(exactly = 1) { event.isCancelled = true }
        verify(exactly = 1) { player.sendMessage("${RED}You cannot use a currency here.") }
    }

    @Test
    fun `a non-coin can be put into a cartography table`() {
        val event = click(InventoryType.CARTOGRAPHY, mockPlainItem(Material.MAP))
        verify(exactly = 0) { event.isCancelled = any() }
    }

    @Test
    fun `a coin can be put into a cartography table when disallowWorkstations is off`() {
        every { plugin.config.getBoolean("currencies.disallowWorkstations") } returns false
        val event = click(InventoryType.CARTOGRAPHY, coin())
        verify(exactly = 0) { event.isCancelled = any() }
    }

    @Test
    fun `a coin cannot be dragged into a brewing stand`() {
        val event = mockk<InventoryDragEvent>(relaxed = true) {
            every { inventory } returns inventoryOf(InventoryType.BREWING)
            every { oldCursor } returns coin()
            every { rawSlots } returns setOf(0)
            every { whoClicked } returns player
        }
        InventoryDragListener(plugin).onInventoryDrag(event)
        verify(exactly = 1) { event.isCancelled = true }
    }

    private fun move(type: InventoryType, item: ItemStack): InventoryMoveItemEvent {
        val event = mockk<InventoryMoveItemEvent>(relaxed = true) {
            every { destination } returns inventoryOf(type)
            every { this@mockk.item } returns item
        }
        InventoryMoveItemListener(plugin).onInventoryMoveItem(event)
        return event
    }

    @ParameterizedTest
    @EnumSource(value = InventoryType::class, names = ["BREWING", "COMPOSTER", "SMITHING", "BEACON"])
    fun `a hopper cannot feed a coin into a block that consumes it`(type: InventoryType) {
        move(type, coin()).let { event -> verify(exactly = 1) { event.isCancelled = true } }
    }

    @Test
    fun `a hopper can feed a coin into a chest`() {
        move(InventoryType.CHEST, coin()).let { event -> verify(exactly = 0) { event.isCancelled = any() } }
    }

    @Test
    fun `a hopper can feed a non-coin into a composter`() {
        move(InventoryType.COMPOSTER, mockPlainItem(Material.WHEAT_SEEDS)).let { event -> verify(exactly = 0) { event.isCancelled = any() } }
    }

    @Test
    fun `the crafter is guarded by disallowCrafting, as it crafts without the crafting event`() {
        assertTrue("CRAFTER" in CoinGuard.CRAFTING.inventoryTypeNames)
        assertEquals("currencies.disallowCrafting", CoinGuard.CRAFTING.configKey)
    }

    @Test
    fun `the player's own crafting grid and a crafting table are left to the crafting event`() {
        every { plugin.config.getBoolean(any()) } returns true
        assertNull(CoinGuard.active(plugin, InventoryType.CRAFTING))
        assertNull(CoinGuard.active(plugin, InventoryType.WORKBENCH))
        assertNull(CoinGuard.active(plugin, InventoryType.PLAYER))
        assertNull(CoinGuard.active(plugin, InventoryType.CHEST))
    }
}
