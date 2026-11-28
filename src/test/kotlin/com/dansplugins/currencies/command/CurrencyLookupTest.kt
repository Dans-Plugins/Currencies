package com.dansplugins.currencies.command

import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.currency.CurrencyService
import com.dansplugins.factionsystem.faction.MfFactionId
import io.mockk.every
import io.mockk.mockk
import org.bukkit.ChatColor.RED
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CurrencyLookupTest {

    private fun currency(id: String, name: String) =
        Currency(id = CurrencyId(id), factionId = MfFactionId("faction"), name = name, item = mockk(relaxed = true))

    private val gold = currency("gold", "Gold")
    private val goldCoin = currency("gold-coin", "Gold Coin")
    private val shinyGold = currency("shiny-gold", "Shiny Gold")

    private fun service(vararg currencies: Currency) = mockk<CurrencyService> {
        // The CurrencyId value class is erased to its String value by the time mockk sees the argument.
        every { getCurrency(any<CurrencyId>()) } answers { currencies.singleOrNull { it.id.value == firstArg<String>() } }
        every { this@mockk.currencies } returns currencies.toList()
    }

    @Test
    fun `a currency is found by id or by name ignoring case`() {
        val service = service(gold, shinyGold)
        assertEquals(CurrencyLookup.Found(shinyGold), service.lookUpCurrency("shiny-gold"))
        assertEquals(CurrencyLookup.Found(shinyGold), service.lookUpCurrency("SHINY gold"))
        assertEquals(CurrencyLookup.NotFound, service.lookUpCurrency("Bronze"))
    }

    @Test
    fun `a name shared by several currencies is ambiguous, not missing`() {
        val otherGold = currency("other-gold", "GOLD")
        assertEquals(CurrencyLookup.Ambiguous(listOf(gold, otherGold)), service(gold, otherGold).lookUpCurrency("Gold"))
    }

    @Test
    fun `the leading arguments naming a currency are split from the rest`() {
        assertEquals(
            LeadingCurrencyLookup.Found(shinyGold, listOf("Dull", "Gold")),
            service(gold, shinyGold).lookUpLeadingCurrency(listOf("Shiny", "Gold", "Dull", "Gold"), firstArgQuoted = false)
        )
        assertEquals(
            LeadingCurrencyLookup.Found(gold, listOf("Royal", "Crown")),
            service(gold, shinyGold).lookUpLeadingCurrency(listOf("Gold", "Royal", "Crown"), firstArgQuoted = false)
        )
    }

    @Test
    fun `a whole input naming a currency leaves nothing over`() {
        assertEquals(
            LeadingCurrencyLookup.Found(goldCoin, emptyList()),
            service(goldCoin).lookUpLeadingCurrency(listOf("Gold", "Coin"), firstArgQuoted = false)
        )
    }

    /** #304: `Gold Coin Silver Coin` could rename `Gold` or `Gold Coin`, so neither is picked. */
    @Test
    fun `leading runs naming different currencies are ambiguous`() {
        assertEquals(
            LeadingCurrencyLookup.Failed(CurrencyLookup.Ambiguous(listOf(gold, goldCoin))),
            service(gold, goldCoin).lookUpLeadingCurrency(listOf("Gold", "Coin", "Silver", "Coin"), firstArgQuoted = false)
        )
    }

    @Test
    fun `a quoted first argument alone is the currency`() {
        assertEquals(
            LeadingCurrencyLookup.Found(goldCoin, listOf("Silver", "Coin")),
            service(gold, goldCoin).lookUpLeadingCurrency(listOf("Gold Coin", "Silver", "Coin"), firstArgQuoted = true)
        )
        assertEquals(
            LeadingCurrencyLookup.Failed(CurrencyLookup.NotFound),
            service(gold).lookUpLeadingCurrency(listOf("Gold Coin", "Silver"), firstArgQuoted = true)
        )
    }

    @Test
    fun `no leading run naming a currency is not found`() {
        assertEquals(
            LeadingCurrencyLookup.Failed(CurrencyLookup.NotFound),
            service(gold).lookUpLeadingCurrency(listOf("Bronze", "Copper"), firstArgQuoted = false)
        )
        assertEquals(
            LeadingCurrencyLookup.Failed(CurrencyLookup.NotFound),
            service(gold).lookUpLeadingCurrency(emptyList(), firstArgQuoted = false)
        )
    }

    @Test
    fun `quoting is detected from the raw arguments`() {
        assertTrue(isFirstArgQuoted(arrayOf("\"Gold", "Coin\"", "x"), listOf("Gold Coin", "x")))
        assertTrue(isFirstArgQuoted(arrayOf("\"Gold\"", "x"), listOf("Gold", "x")))
        assertFalse(isFirstArgQuoted(arrayOf("Gold", "\"x", "y\""), listOf("Gold", "x y")))
        // An empty or unbalanced quote is left as typed, so it is not treated as quoting.
        assertFalse(isFirstArgQuoted(arrayOf("\"\"", "x"), listOf("\"\"", "x")))
        assertFalse(isFirstArgQuoted(emptyArray(), emptyList()))
    }

    @Test
    fun `the ambiguity message lists every candidate with its id`() {
        assertEquals(
            "${RED}That could mean more than one currency: Gold (id gold), Gold Coin (id gold-coin). " +
                "Wrap the currency's name in double quotes, or give its id instead.",
            CurrencyLookup.Ambiguous(listOf(goldCoin, gold)).message
        )
    }
}
