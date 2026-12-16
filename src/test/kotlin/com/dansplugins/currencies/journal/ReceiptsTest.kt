package com.dansplugins.currencies.journal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class ReceiptsTest {

    @Test
    fun `receipts survive a round trip, including awkward currency ids`() {
        val receipts = Receipts(
            purse = PurseReceipt(1_700_000_000_123L, mapOf("gold" to 5, "we|ird,id=1%" to 0)),
            mints = listOf(MintReceipt(UUID.randomUUID(), "go|ld%", 9, 42L), MintReceipt(UUID.randomUUID(), "silver", 1, 43L))
        )
        assertEquals(receipts, Receipts.decode(receipts.encode()))
    }

    @Test
    fun `nothing stored is no receipts`() {
        assertTrue(Receipts.decode(null).isEmpty)
        assertTrue(Receipts.decode("").isEmpty)
        assertEquals("", Receipts().encode())
    }

    @Test
    fun `a damaged line is skipped and the rest is read`() {
        val good = MintReceipt(UUID.randomUUID(), "gold", 3, 7L)
        val text = "garbage\nM|not-a-uuid|gold|3|7\nP|x|\n" + good.encode() + "\nP|5|gold=notanumber"
        val read = Receipts.decode(text)
        assertEquals(listOf(good), read.mints)
        assertNull(read.purse)
    }

    @Test
    fun `when two coinpurse receipts are present the newer one is kept`() {
        val read = Receipts.decode("P|9|gold=1\nP|12|gold=2\nP|10|gold=3")
        assertEquals(12L, read.purse!!.seq)
    }

    @Test
    fun `old mint receipts are forgotten without touching the rest`() {
        val a = MintReceipt(UUID.randomUUID(), "gold", 1, 1L)
        val b = MintReceipt(UUID.randomUUID(), "gold", 2, 2L)
        val r = Receipts(PurseReceipt(1, mapOf("gold" to 1)), listOf(a, b)).withoutMints { it.id == a.id }
        assertEquals(listOf(b), r.mints)
        assertEquals(1L, r.purse!!.seq)
    }

    /** What the main thread pays for a receipt: encoding and decoding text, no database. */
    @Test
    fun `a heavy receipt costs far less than a millisecond to read and write`() {
        val receipts = Receipts(
            PurseReceipt(1L, (1..30).associate { "currency-$it" to it * 100 }),
            (1..60).map { MintReceipt(UUID.randomUUID(), "currency-${it % 30}", it, it.toLong()) }
        )
        repeat(2000) { Receipts.decode(receipts.encode()) } // warm up
        val rounds = 5000
        val start = System.nanoTime()
        repeat(rounds) { Receipts.decode(receipts.encode()) }
        val perRoundMicros = (System.nanoTime() - start) / 1000.0 / rounds
        println("receipts: ${receipts.encode().length} chars, ${"%.1f".format(perRoundMicros)} us per read+write")
        assertTrue(perRoundMicros < 1000, "took $perRoundMicros us")
    }
}
