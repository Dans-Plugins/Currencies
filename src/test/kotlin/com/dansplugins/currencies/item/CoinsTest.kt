package com.dansplugins.currencies.item

import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.factionsystem.faction.MfFactionId
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.ChatColor
import org.bukkit.Material
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CoinsTest {

    private val goldItem = mockCoinItem("gold-id", displayName = "Gold")
    private val gold = currency("gold-id", "Gold", goldItem)
    private val silverItem = mockCoinItem("silver-id", type = Material.IRON_NUGGET, displayName = "Silver")
    private val silver = currency("silver-id", "Silver", silverItem)

    private fun currency(id: String, name: String, item: ItemStack) =
        Currency(id = CurrencyId(id), factionId = MfFactionId("faction"), name = name, item = item)

    @Test
    fun `the key matches the one create stores the currency ID under`() {
        assertEquals("currencies:currencyid", COIN_CURRENCY_ID_KEY.toString())
    }

    @Test
    fun `a coin is recognised by its stored currency ID whatever its display name`() {
        // As after a rename: the coin still carries the old name, which no longer matches the item (#182).
        val coin = mockCoinItem("gold-id", displayName = "Old Gold Name")
        assertSame(gold, listOf(silver, gold).currencyOf(coin))
        assertTrue(listOf(silver, gold).isCoin(coin))
    }

    @Test
    fun `a coin with no display name at all is still recognised by its stored currency ID`() {
        assertSame(gold, listOf(gold).currencyOf(mockCoinItem("gold-id")))
    }

    @Test
    fun `an item with the coin's name and lore but no currency ID is not a coin`() {
        val counterfeit = mockCoinItem(null, displayName = "Gold")
        assertNull(listOf(gold).currencyOf(counterfeit))
        assertFalse(listOf(gold).isCoin(counterfeit))
    }

    @Test
    fun `a plain item without meta is not a coin`() {
        assertFalse(listOf(gold, silver).isCoin(mockPlainItem(Material.GOLD_NUGGET)))
    }

    @Test
    fun `an item carrying a currency ID but of another type is not that currency's coin`() {
        // A smithing upgrade keeps the stored data but changes the item.
        val upgraded = mockCoinItem("gold-id", type = Material.IRON_NUGGET)
        assertNull(listOf(gold).currencyOf(upgraded))
    }

    @Test
    fun `an item carrying an unknown currency ID is not a coin`() {
        assertFalse(listOf(gold).isCoin(mockCoinItem("someone-elses-id")))
    }

    @Test
    fun `a currency whose item carries no ID is still matched by the whole item`() {
        val legacyItem = mockPlainItem(Material.EMERALD)
        val legacy = currency("legacy", "Legacy", legacyItem)
        val coin = mockPlainItem(Material.EMERALD)
        every { legacyItem.isSimilar(coin) } returns true
        assertSame(legacy, listOf(gold, legacy).currencyOf(coin))
    }

    @Test
    fun `an item alike to the items of two currencies counts as a coin but as neither currency`() {
        val first = mockPlainItem(Material.EMERALD)
        val second = mockPlainItem(Material.EMERALD)
        val coin = mockPlainItem(Material.EMERALD)
        every { first.isSimilar(coin) } returns true
        every { second.isSimilar(coin) } returns true
        val currencies = listOf(currency("a", "A", first), currency("b", "B", second))
        assertNull(currencies.currencyOf(coin))
        assertTrue(currencies.isCoin(coin))
    }

    @Test
    fun `null is not a coin`() {
        assertFalse(listOf(gold).isCoin(null))
    }

    @Test
    fun `an item whose meta cannot be read is not taken for a coin by its ID`() {
        val broken = mockk<ItemStack>(relaxed = true) {
            every { hasItemMeta() } returns true
            every { itemMeta } throws IllegalStateException("no server")
        }
        assertNull(broken.coinCurrencyId())
    }

    @Test
    fun `refreshing gives coins with an outdated display name the currency's current name`() {
        val stale = mockCoinItem("gold-id", displayName = "Old Gold Name", amount = 12)
        val current = mockCoinItem("gold-id", displayName = "Gold")
        val notACoin = mockCoinItem(null, displayName = "Old Gold Name")
        val inventory = mockk<Inventory>(relaxed = true) {
            every { contents } returns arrayOf(stale, null, current, notACoin)
        }
        assertEquals(1, refreshCoinNames(inventory, listOf(gold)))
        stale.itemMeta!!.let { meta -> verify(exactly = 1) { meta.setDisplayName("Gold") } }
        verify(exactly = 1) { inventory.setItem(0, stale) }
        verify(exactly = 0) { inventory.setItem(2, any()) }
        verify(exactly = 0) { inventory.setItem(3, any()) }
        notACoin.itemMeta!!.let { meta -> verify(exactly = 0) { meta.setDisplayName(any()) } }
    }

    @Test
    fun `refreshing with no currencies changes nothing`() {
        val inventory = mockk<Inventory>(relaxed = true)
        assertEquals(0, refreshCoinNames(inventory, emptyList()))
        verify(exactly = 0) { inventory.setItem(any(), any()) }
    }

    @Test
    fun `a rename gives the coin item the new name when it carried the old one`() {
        val renamed = renamedCoinItem(gold, "Crown")
        assertSame(goldItem, renamed)
        goldItem.itemMeta!!.let { meta -> verify(exactly = 1) { meta.setDisplayName("Crown") } }
    }

    @Test
    fun `a rename keeps the colour of the coin item's name`() {
        val item = mockCoinItem("gold-id", displayName = "${ChatColor.GOLD}Gold")
        renamedCoinItem(currency("gold-id", "Gold", item), "Crown")
        item.itemMeta!!.let { meta -> verify(exactly = 1) { meta.setDisplayName("${ChatColor.GOLD}Crown") } }
    }

    @Test
    fun `a rename leaves a coin item named something other than the currency alone`() {
        val item = mockCoinItem("gold-id", displayName = "Shiny Nugget")
        assertNull(renamedCoinItem(currency("gold-id", "Gold", item), "Crown"))
    }

    @Test
    fun `a rename leaves an item without the currency's ID alone, so coins matched by the whole item keep counting`() {
        val item = mockCoinItem(null, displayName = "Gold")
        assertNull(renamedCoinItem(currency("gold-id", "Gold", item), "Crown"))
    }
}
