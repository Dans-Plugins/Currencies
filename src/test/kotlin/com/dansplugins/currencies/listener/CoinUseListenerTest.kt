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
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.Cow
import org.bukkit.entity.Player
import org.bukkit.entity.Villager
import org.bukkit.event.Event.Result.DENY
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockDispenseEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerItemConsumeEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class CoinUseListenerTest {

    private val wheat = Currency(id = CurrencyId("wheat-id"), factionId = MfFactionId("faction"), name = "Wheat", item = mockCoinItem("wheat-id", type = Material.WHEAT))
    private val bread = Currency(id = CurrencyId("bread-id"), factionId = MfFactionId("faction"), name = "Bread", item = mockCoinItem("bread-id", type = Material.BREAD))
    private val pumpkin = Currency(id = CurrencyId("pumpkin-id"), factionId = MfFactionId("faction"), name = "Pumpkin", item = mockCoinItem("pumpkin-id", type = Material.PUMPKIN))

    private val plugin = mockk<Currencies>(relaxed = true)
    private val currencyService = plugin.services.currencyService
    private val listener = CoinUseListener(plugin)
    private val playerInventory = mockk<PlayerInventory>(relaxed = true)
    private val player = mockk<Player>(relaxed = true) {
        every { inventory } returns playerInventory
    }

    @BeforeEach
    fun setUp() {
        every { currencyService.currencies } returns listOf(wheat, bread, pumpkin)
        every { plugin.config.getBoolean(DISALLOW_ITEM_USE) } returns true
    }

    private fun interact(item: ItemStack?, action: Action = Action.RIGHT_CLICK_AIR, blockType: Material? = null): PlayerInteractEvent {
        val block = blockType?.let { type -> mockk<Block>(relaxed = true) { every { this@mockk.type } returns type } }
        val event = mockk<PlayerInteractEvent>(relaxed = true) {
            every { this@mockk.action } returns action
            every { this@mockk.item } returns item
            every { clickedBlock } returns block
            every { player } returns this@CoinUseListenerTest.player
        }
        listener.onPlayerInteract(event)
        return event
    }

    @Test
    fun `a food coin cannot be eaten or a coin thrown`() {
        val event = interact(mockCoinItem("bread-id", type = Material.BREAD))
        verify(exactly = 1) { event.setUseItemInHand(DENY) }
    }

    @Test
    fun `a coin cannot be put into a composter`() {
        val event = interact(mockCoinItem("wheat-id", type = Material.WHEAT), Action.RIGHT_CLICK_BLOCK, Material.COMPOSTER)
        verify(exactly = 1) { event.setUseInteractedBlock(DENY) }
        verify(exactly = 1) { event.setUseItemInHand(DENY) }
    }

    @Test
    fun `a block coin cannot be put into a flower pot either`() {
        val event = interact(mockCoinItem("pumpkin-id", type = Material.PUMPKIN), Action.RIGHT_CLICK_BLOCK, Material.FLOWER_POT)
        verify(exactly = 1) { event.setUseInteractedBlock(DENY) }
    }

    @Test
    fun `a block coin clicked on an ordinary block is left to disallowPlacement`() {
        val event = interact(mockCoinItem("pumpkin-id", type = Material.PUMPKIN), Action.RIGHT_CLICK_BLOCK, Material.STONE)
        verify(exactly = 0) { event.setUseItemInHand(any()) }
        verify(exactly = 0) { event.setUseInteractedBlock(any()) }
    }

    @Test
    fun `a coin in hand does not stop a door or chest being opened`() {
        val event = interact(mockCoinItem("wheat-id", type = Material.WHEAT), Action.RIGHT_CLICK_BLOCK, Material.CHEST)
        verify(exactly = 0) { event.setUseInteractedBlock(any()) }
    }

    @Test
    fun `an item that is not a coin can be used`() {
        val event = interact(mockPlainItem(Material.BREAD))
        verify(exactly = 0) { event.setUseItemInHand(any()) }
    }

    @Test
    fun `left clicks are not touched`() {
        val event = interact(mockCoinItem("bread-id", type = Material.BREAD), Action.LEFT_CLICK_AIR)
        verify(exactly = 0) { event.setUseItemInHand(any()) }
    }

    @Test
    fun `coins can be used when disallowItemUse is off`() {
        every { plugin.config.getBoolean(DISALLOW_ITEM_USE) } returns false
        val event = interact(mockCoinItem("bread-id", type = Material.BREAD))
        verify(exactly = 0) { event.setUseItemInHand(any()) }
    }

    @Test
    fun `eating a coin is cancelled`() {
        val event = mockk<PlayerItemConsumeEvent>(relaxed = true) {
            every { item } returns mockCoinItem("bread-id", type = Material.BREAD)
            every { player } returns this@CoinUseListenerTest.player
        }
        listener.onPlayerItemConsume(event)
        verify(exactly = 1) { event.isCancelled = true }
    }

    private fun interactEntity(entity: org.bukkit.entity.Entity, item: ItemStack): PlayerInteractEntityEvent {
        every { playerInventory.getItem(EquipmentSlot.HAND) } returns item
        val event = mockk<PlayerInteractEntityEvent>(relaxed = true) {
            every { rightClicked } returns entity
            every { hand } returns EquipmentSlot.HAND
            every { player } returns this@CoinUseListenerTest.player
        }
        listener.onPlayerInteractEntity(event)
        return event
    }

    @Test
    fun `a coin cannot be fed to an animal`() {
        interactEntity(mockk<Cow>(relaxed = true), mockCoinItem("wheat-id", type = Material.WHEAT)).let { event -> verify(exactly = 1) { event.isCancelled = true } }
    }

    @Test
    fun `a villager can still be traded with while holding a coin`() {
        interactEntity(mockk<Villager>(relaxed = true), mockCoinItem("wheat-id", type = Material.WHEAT)).let { event -> verify(exactly = 0) { event.isCancelled = any() } }
    }

    @Test
    fun `an armour stand can still be dressed while holding a coin`() {
        interactEntity(mockk<ArmorStand>(relaxed = true), mockCoinItem("wheat-id", type = Material.WHEAT)).let { event -> verify(exactly = 0) { event.isCancelled = any() } }
    }

    @Test
    fun `a non-coin can be fed to an animal`() {
        interactEntity(mockk<Cow>(relaxed = true), mockPlainItem(Material.WHEAT)).let { event -> verify(exactly = 0) { event.isCancelled = any() } }
    }

    private fun dispense(blockType: Material, item: ItemStack): BlockDispenseEvent {
        val event = mockk<BlockDispenseEvent>(relaxed = true) {
            every { block } returns mockk(relaxed = true) { every { type } returns blockType }
            every { this@mockk.item } returns item
        }
        listener.onBlockDispense(event)
        return event
    }

    @Test
    fun `a dispenser cannot fire or use a coin`() {
        dispense(Material.DISPENSER, mockCoinItem("bread-id", type = Material.BREAD)).let { event -> verify(exactly = 1) { event.isCancelled = true } }
    }

    @Test
    fun `a dropper can still drop a coin, which keeps it whole`() {
        dispense(Material.DROPPER, mockCoinItem("bread-id", type = Material.BREAD)).let { event -> verify(exactly = 0) { event.isCancelled = any() } }
    }

    @Test
    fun `blocks that take the item clicked on them are recognised by name`() {
        assertTrue(takesItemWhenClicked(Material.COMPOSTER))
        assertTrue(takesItemWhenClicked(Material.CAMPFIRE))
        assertTrue(takesItemWhenClicked(Material.POTTED_POPPY))
        assertTrue(takesItemWhenClicked(Material.WATER_CAULDRON))
        assertTrue(takesItemWhenClicked(Material.OAK_SIGN))
        assertFalse(takesItemWhenClicked(Material.CHEST))
        assertFalse(takesItemWhenClicked(Material.OAK_DOOR))
    }
}
