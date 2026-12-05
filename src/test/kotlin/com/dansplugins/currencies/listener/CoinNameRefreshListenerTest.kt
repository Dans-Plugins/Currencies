package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.coinpurse.CoinpurseInventoryHolder
import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.item.mockCoinItem
import com.dansplugins.factionsystem.faction.MfFactionId
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.PlayerInventory
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class CoinNameRefreshListenerTest {

    private val crown = Currency(id = CurrencyId("crown-id"), factionId = MfFactionId("faction"), name = "Crown", item = mockCoinItem("crown-id", displayName = "Crown"))

    private val plugin = mockk<Currencies>(relaxed = true)
    private val currencyService = plugin.services.currencyService
    private val listener = CoinNameRefreshListener(plugin)

    private val staleInHand = mockCoinItem("crown-id", displayName = "Gold", amount = 5)
    private val staleInEnderChest = mockCoinItem("crown-id", displayName = "Gold", amount = 7)
    private val playerInventory = mockk<PlayerInventory>(relaxed = true) {
        every { contents } returns arrayOf(staleInHand)
    }
    private val enderChest = mockk<Inventory>(relaxed = true) {
        every { contents } returns arrayOf(staleInEnderChest)
    }
    private val player = mockk<Player>(relaxed = true) {
        every { inventory } returns playerInventory
        every { this@mockk.enderChest } returns this@CoinNameRefreshListenerTest.enderChest
    }

    @BeforeEach
    fun setUp() {
        every { currencyService.currencies } returns listOf(crown)
    }

    @Test
    fun `coins carried or in the ender chest take the currency's current name when the player joins`() {
        listener.onPlayerJoin(mockk<PlayerJoinEvent>(relaxed = true) { every { player } returns this@CoinNameRefreshListenerTest.player })
        verify(exactly = 1) { playerInventory.setItem(0, staleInHand) }
        verify(exactly = 1) { enderChest.setItem(0, staleInEnderChest) }
    }

    @Test
    fun `coins in an opened chest take the currency's current name`() {
        val staleInChest = mockCoinItem("crown-id", displayName = "Gold")
        val chest = mockk<Inventory>(relaxed = true) {
            every { type } returns InventoryType.CHEST
            every { holder } returns null
            every { contents } returns arrayOf(null, staleInChest)
        }
        listener.onInventoryOpen(mockk<InventoryOpenEvent>(relaxed = true) {
            every { inventory } returns chest
            every { this@mockk.player } returns this@CoinNameRefreshListenerTest.player
        })
        verify(exactly = 1) { chest.setItem(1, staleInChest) }
        verify(exactly = 1) { playerInventory.setItem(0, staleInHand) }
    }

    @Test
    fun `an opened coinpurse is not touched, as it is filled with fresh coins`() {
        val coinpurse = mockk<Inventory>(relaxed = true) {
            every { type } returns InventoryType.CHEST
            every { holder } returns mockk<CoinpurseInventoryHolder>()
        }
        listener.onInventoryOpen(mockk<InventoryOpenEvent>(relaxed = true) {
            every { inventory } returns coinpurse
            every { this@mockk.player } returns this@CoinNameRefreshListenerTest.player
        })
        verify(exactly = 0) { coinpurse.contents }
    }

    @Test
    fun `a failure while refreshing is logged and never stops the player joining`() {
        every { playerInventory.contents } throws IllegalStateException("boom")
        listener.onPlayerJoin(mockk<PlayerJoinEvent>(relaxed = true) { every { player } returns this@CoinNameRefreshListenerTest.player })
        verify(exactly = 1) { plugin.logger.log(java.util.logging.Level.WARNING, any<String>(), any<Throwable>()) }
    }
}
