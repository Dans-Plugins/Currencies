package com.dansplugins.currencies.coinpurse

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.config.CurrenciesConfig
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder

class CoinpurseInventoryHolder(plugin: Currencies) : InventoryHolder {

    private val _inventory: Inventory = plugin.server.createInventory(this, CurrenciesConfig.coinpurseSlots(plugin.config), "Coinpurse")

    override fun getInventory(): Inventory {
        return _inventory
    }

}