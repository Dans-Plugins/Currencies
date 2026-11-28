package com.dansplugins.currencies.command

import preponderous.ponder.command.unquote

/**
 * Strips the double quotes Bukkit leaves on a multi-word argument, the way Ponder's [unquote] does,
 * but never lets a player's input crash the command.
 *
 * Ponder's [unquote] throws [StringIndexOutOfBoundsException] on an argument that is an empty or
 * unbalanced pair of quotes (`""` or `"`), which reached the player as "An internal error occurred".
 * This falls back to the arguments as given instead. It also guarantees a non-empty array never
 * unquotes to nothing, since the callers that check `args.isEmpty()` *before* unquoting index
 * `[0]` straight afterwards.
 *
 * Bukkit splits a command on every single space, so a doubled or trailing space arrives as an empty
 * argument (`/currency rename Gold ` is `["Gold", ""]`). Empty arguments are dropped, so they can
 * neither be taken as a value (renaming `Gold` to an empty name) nor break a multi-word name apart.
 * A command made only of empty arguments still unquotes to them, keeping the guarantee above.
 */
fun Array<out String>.unquoteSafely(): List<String> {
    val unquoted = try {
        unquote().toList()
    } catch (e: StringIndexOutOfBoundsException) {
        toList()
    }.filter { it.isNotEmpty() }
    return if (unquoted.isEmpty() && isNotEmpty()) toList() else unquoted
}
