package com.dansplugins.currencies.item

import io.mockk.every
import io.mockk.mockk
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType

/**
 * A mocked item stack carrying [currencyId] where `/currency create` stores it, and [displayName].
 * Real item meta needs a running server, so the meta and its data container are mocked as well.
 * [ItemStack.isSimilar] answers false unless stubbed, so a match can only come from the stored ID.
 */
fun mockCoinItem(
    currencyId: String?,
    type: Material = Material.GOLD_NUGGET,
    displayName: String? = null,
    amount: Int = 1
): ItemStack {
    val container = mockk<PersistentDataContainer>(relaxed = true) {
        every { get(COIN_CURRENCY_ID_KEY, PersistentDataType.STRING) } returns currencyId
    }
    val meta = mockk<ItemMeta>(relaxed = true) {
        every { persistentDataContainer } returns container
        every { hasDisplayName() } returns (displayName != null)
        every { this@mockk.displayName } returns (displayName ?: "")
    }
    val item = mockk<ItemStack>(relaxed = true)
    every { item.hasItemMeta() } returns true
    every { item.itemMeta } returns meta
    every { item.type } returns type
    every { item.amount } returns amount
    every { item.isSimilar(any()) } returns false
    every { item.clone() } returns item
    return item
}

/** A mocked plain item of [type]: no item meta, so no currency ID. */
fun mockPlainItem(type: Material = Material.STONE, amount: Int = 1): ItemStack = mockk(relaxed = true) {
    every { hasItemMeta() } returns false
    every { this@mockk.type } returns type
    every { this@mockk.amount } returns amount
    every { isSimilar(any()) } returns false
}
