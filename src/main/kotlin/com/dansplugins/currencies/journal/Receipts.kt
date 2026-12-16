package com.dansplugins.currencies.journal

import java.util.UUID

/**
 * What a player's saved data says about coin moves the database may not have recorded yet (#332).
 *
 * The inventory and the player's persistent data container are written together, in one file, so a
 * receipt added in the same tick as the inventory change reaches the disk if, and only if, the
 * change does. After a crash the receipts in the file and the rows in the database together say
 * which side of a move survived, and [CoinLedger] makes the missing side good.
 */
data class Receipts(
    /** The newest save of the coinpurse's contents that was written to this file, if any. */
    val purse: PurseReceipt? = null,
    /** Mints whose coins were handed over in this file, until they are old enough to forget. */
    val mints: List<MintReceipt> = emptyList(),
    /** The player these receipts were written for; null in data written before the owner was recorded. */
    val owner: String? = null
) {
    val isEmpty: Boolean get() = purse == null && mints.isEmpty()

    fun withOwner(id: String?) = if (id == null) this else copy(owner = id)

    fun withPurse(receipt: PurseReceipt) = copy(purse = receipt)

    fun withMint(receipt: MintReceipt) = copy(mints = mints + receipt)

    /** Drops mint receipts that [forget] says are no longer needed. */
    fun withoutMints(forget: (MintReceipt) -> Boolean) = copy(mints = mints.filterNot(forget))

    /** One line per receipt, so a damaged line costs only itself. */
    fun encode(): String = buildList {
        owner?.let { add("O|$it") }
        purse?.let { add(it.encode()) }
        mints.forEach { add(it.encode()) }
    }.joinToString("\n")

    companion object {
        /** Reads what [encode] wrote. Lines that cannot be read are skipped rather than failing the join. */
        fun decode(text: String?): Receipts {
            if (text.isNullOrBlank()) return Receipts()
            var purse: PurseReceipt? = null
            val mints = mutableListOf<MintReceipt>()
            var owner: String? = null
            for (line in text.lineSequence()) {
                val parts = line.split('|')
                try {
                    when (parts.firstOrNull()) {
                        "P" -> PurseReceipt.decode(parts)?.let { if (purse == null || it.seq > purse!!.seq) purse = it }
                        "O" -> owner = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
                        "M" -> MintReceipt.decode(parts)?.let(mints::add)
                    }
                } catch (e: RuntimeException) {
                    // skipped
                }
            }
            return Receipts(purse, mints, owner)
        }
    }
}

/**
 * The coinpurse's contents as one save wrote them: [totals] is the whole balance of each currency
 * (absent currencies are not listed), numbered by [seq] so that a save is never replaced by an
 * older one. Applying it twice changes nothing.
 */
data class PurseReceipt(val seq: Long, val totals: Map<String, Int>) {
    fun encode(): String = "P|$seq|" + totals.entries.joinToString(",") { "${it.key.replace("%", "%25").replace(",", "%2C").replace("=", "%3D").replace("|", "%7C")}=${it.value}" }

    companion object {
        fun decode(parts: List<String>): PurseReceipt? {
            if (parts.size < 3) return null
            val seq = parts[1].toLongOrNull() ?: return null
            val totals = parts[2].split(',').filter(String::isNotEmpty).associate { entry ->
                val (key, value) = entry.split('=', limit = 2)
                key.replace("%7C", "|").replace("%3D", "=").replace("%2C", ",").replace("%25", "%") to value.toInt()
            }
            return PurseReceipt(seq, totals)
        }
    }
}

/** A mint whose coins were given in this file. [id] names its row in the database. */
data class MintReceipt(val id: UUID, val currencyId: String, val amount: Int, val createdMillis: Long) {
    fun encode(): String = "M|$id|${currencyId.replace("%", "%25").replace("|", "%7C")}|$amount|$createdMillis"

    companion object {
        fun decode(parts: List<String>): MintReceipt? {
            if (parts.size < 5) return null
            return MintReceipt(
                UUID.fromString(parts[1]),
                parts[2].replace("%7C", "|").replace("%25", "%"),
                parts[3].toInt(),
                parts[4].toLong()
            )
        }
    }
}
