package com.dansplugins.currencies.config

import org.bukkit.configuration.ConfigurationSection

/**
 * The gameplay settings in `config.yml`, read so that a bad value can never break a command.
 *
 * Bukkit already answers `getBoolean` and `getDouble` with the bundled default when a value has the
 * wrong type (a quoted `"false"`, say), but says nothing about it, and it takes any number at all:
 * a negative or non-finite `powerCost` would hand power to the player minting, or write `NaN` into
 * their Medieval Factions power, and a `coinpurse.slots` that is not a multiple of 9 from 9 to 54
 * made every attempt to open the coinpurse fail. [problems] lists every such value for the startup
 * log, and the getters here apply the default in its place.
 */
object CurrenciesConfig {

    const val COINPURSE_SLOTS = "coinpurse.slots"
    const val POWER_COST = "currencies.powerCost"

    const val DEFAULT_COINPURSE_SLOTS = 54
    const val DEFAULT_POWER_COST = 1.0

    /** Every boolean setting, with the default `config.yml` ships. */
    val BOOLEAN_DEFAULTS: Map<String, Boolean> = linkedMapOf(
        "currencies.showAmountMinted" to true,
        "currencies.powerCostEnabled" to true,
        "currencies.itemCostEnabled" to true,
        "currencies.disallowCrafting" to true,
        "currencies.disallowSmelting" to true,
        "currencies.disallowPlacement" to true,
        "currencies.disallowAnvilUsage" to true
    )

    /** The coinpurse's size: [COINPURSE_SLOTS] when it is a multiple of 9 from 9 to 54, otherwise 54. */
    fun coinpurseSlots(config: ConfigurationSection): Int {
        // getInt would round 27.5 down to a valid 27; problems reports it, so it is not used.
        val raw = config.get(COINPURSE_SLOTS)
        if (raw is Number && raw.toDouble() != raw.toInt().toDouble()) return DEFAULT_COINPURSE_SLOTS
        return validSlots(config.getInt(COINPURSE_SLOTS)) ?: DEFAULT_COINPURSE_SLOTS
    }

    /** The power each coin costs: [POWER_COST] when it is a finite number of at least 0, otherwise 1. */
    fun powerCost(config: ConfigurationSection): Double =
        validPowerCost(config.getDouble(POWER_COST)) ?: DEFAULT_POWER_COST

    /** One line per setting whose value is missing or unusable, saying what is used instead. */
    fun problems(config: ConfigurationSection): List<String> = buildList {
        val slots = config.get(COINPURSE_SLOTS)
        if (validSlots(slots) == null) {
            add("$COINPURSE_SLOTS is ${describe(slots)}, but it must be a multiple of 9 from 9 to 54; using $DEFAULT_COINPURSE_SLOTS.")
        }
        val powerCost = config.get(POWER_COST)
        if (validPowerCost(powerCost) == null) {
            add("$POWER_COST is ${describe(powerCost)}, but it must be a number of at least 0; using ${DEFAULT_POWER_COST}.")
        }
        BOOLEAN_DEFAULTS.forEach { (key, default) ->
            val value = config.get(key)
            if (value !is Boolean) {
                add("$key is ${describe(value)}, but it must be true or false (unquoted); using $default.")
            }
        }
    }

    private fun validSlots(value: Any?): Int? {
        if (value !is Number) return null
        val asDouble = value.toDouble()
        val slots = value.toInt()
        if (asDouble != slots.toDouble()) return null
        return slots.takeIf { it in 9..54 && it % 9 == 0 }
    }

    private fun validPowerCost(value: Any?): Double? =
        (value as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 }

    private fun describe(value: Any?): String = when (value) {
        null -> "missing"
        is String -> "\"$value\" (text)"
        is ConfigurationSection -> "a section"
        else -> value.toString()
    }
}
