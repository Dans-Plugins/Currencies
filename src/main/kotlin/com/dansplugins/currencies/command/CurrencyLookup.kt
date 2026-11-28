package com.dansplugins.currencies.command

import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.currency.CurrencyService
import org.bukkit.ChatColor.RED

const val NO_SUCH_CURRENCY_MESSAGE = "There is no currency by that name."

/** The outcome of looking a currency up from what a player typed. */
sealed interface CurrencyLookup {
    data class Found(val currency: Currency) : CurrencyLookup

    /** No single currency was found; [message] is the red message telling the player why. */
    sealed interface Failure : CurrencyLookup {
        val message: String
    }

    object NotFound : Failure {
        override val message = "$RED$NO_SUCH_CURRENCY_MESSAGE"
    }

    /** More than one currency answers to what was typed, so none is picked. Their ids are listed, since an id always picks out one. */
    data class Ambiguous(val currencies: List<Currency>) : Failure {
        override val message: String
            get() = "${RED}That could mean more than one currency: " +
                currencies.sortedBy { it.name }.joinToString(", ") { "${it.name} (id ${it.id.value})" } +
                ". Wrap the currency's name in double quotes, or give its id instead."
    }
}

/**
 * Looks a currency up by its id, then by its name ignoring case.
 *
 * [CurrencyService.getCurrency] by name answers null both when no currency has the name and when
 * several do (it uses `singleOrNull`), which told a player there was "no currency by that name"
 * when there were two. Names are matched here directly so the two cases can be told apart.
 */
fun CurrencyService.lookUpCurrency(nameOrId: String): CurrencyLookup {
    getCurrency(CurrencyId(nameOrId))?.let { return CurrencyLookup.Found(it) }
    val matches = currencies.filter { it.name.equals(nameOrId, ignoreCase = true) }
    return when (matches.size) {
        0 -> CurrencyLookup.NotFound
        1 -> CurrencyLookup.Found(matches.single())
        else -> CurrencyLookup.Ambiguous(matches)
    }
}

/** A currency named at the start of a command's arguments, and the arguments left after it. */
sealed interface LeadingCurrencyLookup {
    data class Found(val currency: Currency, val rest: List<String>) : LeadingCurrencyLookup
    data class Failed(val lookup: CurrencyLookup.Failure) : LeadingCurrencyLookup
}

/**
 * Finds the currency named at the start of [args] (already unquoted), for commands of the form
 * `<currency> <text>` such as `/currency set name` and `/currency set description` (#304).
 *
 * - When the player quoted the first argument ([firstArgQuoted]), it alone is the currency.
 * - Otherwise every leading run of arguments is tried as a currency name or id. If exactly one
 *   currency answers, it is used, and the arguments after the longest run naming it are the rest.
 *   If runs of different lengths name different currencies (`Gold` and `Gold Coin` for
 *   `Gold Coin Silver`), the input is refused as ambiguous rather than guessing, so the wrong
 *   currency can never be changed.
 */
fun CurrencyService.lookUpLeadingCurrency(args: List<String>, firstArgQuoted: Boolean): LeadingCurrencyLookup {
    if (args.isEmpty()) return LeadingCurrencyLookup.Failed(CurrencyLookup.NotFound)
    if (firstArgQuoted) {
        return when (val lookup = lookUpCurrency(args[0])) {
            is CurrencyLookup.Found -> LeadingCurrencyLookup.Found(lookup.currency, args.drop(1))
            is CurrencyLookup.Failure -> LeadingCurrencyLookup.Failed(lookup)
        }
    }
    val found = mutableListOf<Pair<Int, Currency>>()
    for (length in 1..args.size) {
        when (val lookup = lookUpCurrency(args.take(length).joinToString(" "))) {
            is CurrencyLookup.Found -> found += length to lookup.currency
            is CurrencyLookup.Ambiguous -> return LeadingCurrencyLookup.Failed(lookup)
            CurrencyLookup.NotFound -> Unit
        }
    }
    val candidates = found.map { it.second }.distinctBy { it.id }
    return when (candidates.size) {
        0 -> LeadingCurrencyLookup.Failed(CurrencyLookup.NotFound)
        1 -> LeadingCurrencyLookup.Found(candidates.single(), args.drop(found.maxOf { it.first }))
        else -> LeadingCurrencyLookup.Failed(CurrencyLookup.Ambiguous(candidates))
    }
}

/**
 * Whether the player wrapped the first argument in double quotes, as Bukkit hands it over before
 * unquoting: it starts with a quote and unquoting changed it.
 */
fun isFirstArgQuoted(rawArgs: Array<out String>, unquotedArgs: List<String>): Boolean {
    val firstRaw = rawArgs.firstOrNull { it.isNotEmpty() } ?: return false
    return firstRaw.startsWith("\"") && unquotedArgs.firstOrNull() != firstRaw
}
