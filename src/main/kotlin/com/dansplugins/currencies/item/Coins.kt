package com.dansplugins.currencies.item

import com.dansplugins.currencies.currency.Currency
import org.bukkit.ChatColor
import org.bukkit.NamespacedKey
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType

/**
 * The key under which `/currency create` stores the currency's ID on its coin item
 * (`NamespacedKey(plugin, "currencyId")`, which Bukkit lower-cases). Built from the string so it
 * needs no plugin instance.
 */
@Suppress("DEPRECATION")
val COIN_CURRENCY_ID_KEY: NamespacedKey = NamespacedKey("currencies", "currencyid")

/**
 * The currency ID stored on [this] item by `/currency create`, or null when it has none or it
 * cannot be read. Players in survival cannot write this value, which is what makes a coin a coin.
 */
fun ItemStack.coinCurrencyId(): String? = try {
    if (!hasItemMeta()) null
    else itemMeta?.persistentDataContainer?.get(COIN_CURRENCY_ID_KEY, PersistentDataType.STRING)
} catch (e: RuntimeException) {
    null
}

/** Whether [item] is no item at all: null, empty or air. */
fun isEmptyItem(item: ItemStack?): Boolean = item == null || item.amount <= 0 || item.type.isAir

/**
 * The currency [item] is a coin of, or null when it is not a coin.
 *
 * A coin is recognised by the currency ID `/currency create` stored on it, together with the
 * currency item's type. Its display name, lore, damage or enchantments do not matter, so a coin
 * still counts after the currency is renamed (#182), after its item data is upgraded by a new
 * Minecraft version, and after a player renames it. An item carrying no currency ID (a currency
 * made before IDs were stored on coins) is matched with [ItemStack.isSimilar] as before. An item
 * with the same name and lore but no currency ID is never a coin of a currency whose item has one.
 */
fun List<Currency>.currencyOf(item: ItemStack?): Currency? {
    if (item == null) return null
    val id = item.coinCurrencyId()
    if (id != null) {
        firstOrNull { it.id.value == id && it.item.type == item.type }?.let { return it }
    }
    // Two such currencies whose items are alike cannot be told apart: neither is chosen.
    return filter { currency -> currency.item.isSimilar(item) }.singleOrNull()
}

/**
 * Whether [item] is a coin of any of these currencies. Unlike [currencyOf], true for an item alike
 * to the items of several currencies, so that guards treat it as a coin.
 */
fun List<Currency>.isCoin(item: ItemStack?): Boolean =
    item != null && (currencyOf(item) != null || any { it.item.isSimilar(item) })

/** The display name of [this] item, or null when it has none. */
fun ItemStack.displayNameOrNull(): String? {
    if (!hasItemMeta()) return null
    val meta = itemMeta ?: return null
    return if (meta.hasDisplayName()) meta.displayName else null
}

/**
 * Gives every coin in [inventory] its currency's current display name, so coins made before a
 * rename take the new name (#182). Only coins recognised by their stored currency ID are changed,
 * and only their display name: amount, damage, enchantments and lore are kept. Returns how many
 * stacks were changed.
 */
fun refreshCoinNames(inventory: Inventory, currencies: List<Currency>): Int {
    if (currencies.isEmpty()) return 0
    var changed = 0
    val contents = inventory.contents
    contents.forEachIndexed { slot, item ->
        if (item == null || isEmptyItem(item)) return@forEachIndexed
        val id = item.coinCurrencyId() ?: return@forEachIndexed
        val currency = currencies.firstOrNull { it.id.value == id && it.item.type == item.type } ?: return@forEachIndexed
        val wanted = currency.item.displayNameOrNull()
        if (item.displayNameOrNull() == wanted) return@forEachIndexed
        val meta = item.itemMeta ?: return@forEachIndexed
        meta.setDisplayName(wanted)
        val updated = item.clone()
        updated.itemMeta = meta
        inventory.setItem(slot, updated)
        changed++
    }
    return changed
}

/**
 * Whether [currency]'s coin item takes the currency's new name on a rename: it carries its own
 * currency ID and its display name (colour codes aside) is the currency's current name.
 */
fun coinItemFollowsRename(currency: Currency): Boolean {
    val item = currency.item
    if (item.coinCurrencyId() != currency.id.value) return false
    val displayName = item.displayNameOrNull() ?: return false
    return ChatColor.stripColor(displayName) == currency.name
}

/**
 * The item [currency]'s coins should carry once it is renamed to [newName], or null when the item
 * is to stay as it is. The display name follows the currency's name only when it was that name
 * (its colour codes kept), and only for an item carrying the currency's own ID, since coins of an
 * item without one are recognised by their whole item data and would stop counting (#182).
 */
fun renamedCoinItem(currency: Currency, newName: String): ItemStack? {
    if (!coinItemFollowsRename(currency)) return null
    val item = currency.item
    val displayName = item.displayNameOrNull() ?: return null
    val renamed = item.clone()
    val meta = renamed.itemMeta ?: return null
    meta.setDisplayName(ChatColor.getLastColors(displayName) + newName)
    renamed.itemMeta = meta
    return renamed
}
