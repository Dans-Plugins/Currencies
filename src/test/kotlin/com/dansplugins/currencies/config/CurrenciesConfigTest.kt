package com.dansplugins.currencies.config

import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class CurrenciesConfigTest {

    /** As the plugin's config is loaded: the operator's file over the defaults bundled in the jar. */
    private fun config(yaml: String): YamlConfiguration {
        val defaults = YamlConfiguration().apply {
            set(CurrenciesConfig.COINPURSE_SLOTS, 54)
            set(CurrenciesConfig.POWER_COST, 1)
            CurrenciesConfig.BOOLEAN_DEFAULTS.forEach { (key, value) -> set(key, value) }
        }
        return YamlConfiguration().apply {
            loadFromString(yaml)
            setDefaults(defaults)
        }
    }

    private val shipped = """
        coinpurse:
          slots: 54
        currencies:
          showAmountMinted: true
          powerCostEnabled: true
          powerCost: 1
          itemCostEnabled: true
          disallowCrafting: true
          disallowSmelting: true
          disallowPlacement: true
          disallowAnvilUsage: true
    """.trimIndent()

    @Test
    fun `the shipped settings have no problems`() {
        val config = config(shipped)

        assertEquals(emptyList<String>(), CurrenciesConfig.problems(config))
        assertEquals(54, CurrenciesConfig.coinpurseSlots(config))
        assertEquals(1.0, CurrenciesConfig.powerCost(config))
    }

    @Test
    fun `an empty file falls back to the bundled defaults without problems`() {
        val config = config("")

        assertEquals(emptyList<String>(), CurrenciesConfig.problems(config))
        assertEquals(54, CurrenciesConfig.coinpurseSlots(config))
    }

    @ParameterizedTest
    @ValueSource(ints = [9, 18, 27, 36, 45, 54])
    fun `a multiple of 9 from 9 to 54 is used as the coinpurse size`(slots: Int) {
        val config = config("coinpurse:\n  slots: $slots")

        assertEquals(slots, CurrenciesConfig.coinpurseSlots(config))
        assertEquals(emptyList<String>(), CurrenciesConfig.problems(config))
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-9", "10", "63", "27.5", "'27'", "lots"])
    fun `any other coinpurse size is reported and 54 used`(slots: String) {
        val config = config("coinpurse:\n  slots: $slots")

        assertEquals(54, CurrenciesConfig.coinpurseSlots(config))
        val problems = CurrenciesConfig.problems(config)
        assertEquals(1, problems.size, problems.toString())
        assertTrue(problems.single().startsWith("coinpurse.slots is "), problems.single())
        assertTrue(problems.single().endsWith("using 54."), problems.single())
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "0.5", "1", "2", "100"])
    fun `a power cost of at least 0 is used`(cost: String) {
        val config = config("currencies:\n  powerCost: $cost")

        assertEquals(cost.toDouble(), CurrenciesConfig.powerCost(config))
        assertEquals(emptyList<String>(), CurrenciesConfig.problems(config))
    }

    /** A negative cost would give power to the player minting; NaN would be written into their power. */
    @ParameterizedTest
    @ValueSource(strings = ["-1", "-0.5", ".nan", ".inf", "-.inf", "'2'", "free"])
    fun `a negative, non-finite or non-numeric power cost is reported and 1 used`(cost: String) {
        val config = config("currencies:\n  powerCost: $cost")

        assertEquals(1.0, CurrenciesConfig.powerCost(config))
        val problems = CurrenciesConfig.problems(config)
        assertEquals(1, problems.size, problems.toString())
        assertTrue(problems.single().startsWith("currencies.powerCost is "), problems.single())
    }

    @Test
    fun `a boolean written as text is reported with the default used`() {
        val config = config("currencies:\n  disallowPlacement: 'false'\n  itemCostEnabled: false")

        // Quoted 'false' is text, which Bukkit reads as the bundled default.
        assertEquals(true, config.getBoolean("currencies.disallowPlacement"))
        assertEquals(false, config.getBoolean("currencies.itemCostEnabled"))
        assertEquals(
            listOf("currencies.disallowPlacement is \"false\" (text), but it must be true or false (unquoted); using true."),
            CurrenciesConfig.problems(config)
        )
    }

    @Test
    fun `a value with no defaults behind it is reported as missing`() {
        val config = YamlConfiguration()

        val problems = CurrenciesConfig.problems(config)

        assertEquals(2 + CurrenciesConfig.BOOLEAN_DEFAULTS.size, problems.size)
        assertTrue(problems.all { " is missing, " in it }, problems.toString())
        assertEquals(54, CurrenciesConfig.coinpurseSlots(config))
    }

    @Test
    fun `a section where a value belongs is reported`() {
        val config = config("currencies:\n  powerCost:\n    amount: 2")

        assertEquals(
            listOf("currencies.powerCost is a section, but it must be a number of at least 0; using 1.0."),
            CurrenciesConfig.problems(config)
        )
        assertEquals(1.0, CurrenciesConfig.powerCost(config))
    }
}
