package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.coinpurse.CoinpurseSaves
import com.dansplugins.currencies.journal.CoinJournal
import com.dansplugins.currencies.journal.CoinLedger
import com.dansplugins.currencies.journal.JournalTestDb
import com.dansplugins.currencies.journal.MintReceipt
import com.dansplugins.currencies.journal.PurseReceipt
import com.dansplugins.currencies.journal.Receipts
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class CoinRecoveryListenerTest {
    private val db = JournalTestDb()
    private var now = 5_000_000L
    private val ledger = CoinLedger(db.dsl)
    private val uuid = UUID.randomUUID()
    private val key = uuid.toString()
    private val saves = CoinpurseSaves()
    private val stored = mutableMapOf<String, String>()
    private val container = mockk<PersistentDataContainer>(relaxed = true) {
        every { get(any(), PersistentDataType.STRING) } answers { stored["r"] }
        every { set(any(), PersistentDataType.STRING, any<String>()) } answers { stored["r"] = thirdArg() }
        every { remove(any()) } answers { stored.remove("r"); Unit }
    }
    private val player = mockk<Player>(relaxed = true) {
        every { uniqueId } returns uuid
        every { persistentDataContainer } returns container
    }
    private val plugin = mockk<Currencies>(relaxed = true) { every { name } returns "currencies" }
    private val listener = CoinRecoveryListener(plugin)

    init {
        every { plugin.coinpurseSaves } returns saves
        every { plugin.server.getPlayer(uuid) } returns player
        every { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) } answers { secondArg<Runnable>().run(); mockk(relaxed = true) }
        every { plugin.server.scheduler.runTask(plugin, any<Runnable>()) } answers { secondArg<Runnable>().run(); mockk(relaxed = true) }
        every { plugin.server.onlinePlayers } returns listOf(player)
        db.addCurrency("gold", 0)
    }

    @AfterEach
    fun close() = db.close()

    private fun join(journal: CoinJournal) {
        every { plugin.coinJournal } returns journal
        listener.onJoin(mockk<PlayerJoinEvent>(relaxed = true) { every { this@mockk.player } returns this@CoinRecoveryListenerTest.player })
    }

    @Test
    fun `a join applies the receipts in the player's data and leaves the coinpurse free`() {
        stored["r"] = Receipts(PurseReceipt(9, mapOf("gold" to 6))).encode()
        join(CoinJournal(ledger, { now }, startedAt = now))
        assertEquals(6, db.balance(key, "gold"))
        assertFalse(saves.isSaving(uuid))
    }

    @Test
    fun `the coinpurse cannot open while the receipts are being applied`() {
        var savingDuring = false
        every { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) } answers {
            savingDuring = saves.isSaving(uuid)
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }
        join(CoinJournal(ledger, { now }, startedAt = now))
        assertTrue(savingDuring)
        assertFalse(saves.isSaving(uuid))
    }

    @Test
    fun `a mint cut off by a crash is credited and the player told`() {
        ledger.reserveMint(UUID.randomUUID(), key, "gold", 4, now - 100)
        val messages = mutableListOf<String>()
        every { player.sendMessage(capture(messages)) } returns Unit
        join(CoinJournal(ledger, { now }, startedAt = now))
        assertEquals(4, db.balance(key, "gold"))
        assertEquals(1, messages.size)
        assertTrue(messages.single().contains("4 x"), messages.single())
    }

    @Test
    fun `old settled receipts are removed from the player's data`() {
        val old = MintReceipt(UUID.randomUUID(), "gold", 1, now - CoinJournal.RECEIPT_RETENTION_MILLIS - 1)
        val young = MintReceipt(UUID.randomUUID(), "gold", 1, now - 5)
        db.addCurrency("silver", 0)
        stored["r"] = Receipts(mints = listOf(old, young)).encode()
        join(CoinJournal(ledger, { now }, startedAt = now))
        assertEquals(listOf(young), Receipts.decode(stored["r"]).mints)
    }

    /** Tasks the listener asked to run later; the test runs them when it says so. */
    private val later = mutableListOf<Pair<Long, Runnable>>()

    private fun collectLaterTasks() {
        every { plugin.server.scheduler.runTaskLater(plugin, any<Runnable>(), any<Long>()) } answers {
            later += thirdArg<Long>() to secondArg<Runnable>(); mockk(relaxed = true)
        }
    }

    private fun runNextLater() { val (_, task) = later.removeAt(0); task.run() }

    private fun breakDatabase() = db.connection.createStatement().use { it.execute("alter table `currencies_purse_seq` rename to `currencies_purse_seq_gone`") }
    private fun fixDatabase() = db.connection.createStatement().use { it.execute("alter table `currencies_purse_seq_gone` rename to `currencies_purse_seq`") }

    @Test
    fun `a database failure at join keeps the coinpurse closed, tells the player, and is tried again`() {
        collectLaterTasks()
        val messages = mutableListOf<String>()
        every { player.sendMessage(capture(messages)) } returns Unit
        breakDatabase()
        stored["r"] = Receipts(PurseReceipt(9, mapOf("gold" to 6))).encode()
        join(CoinJournal(ledger, { now }, startedAt = now))
        assertTrue(stored["r"]!!.contains("P|9"))
        assertTrue(saves.isSaving(uuid), "a purse filled from the stale balance would copy coins")
        verify { plugin.logger.log(java.util.logging.Level.SEVERE, any<String>(), any<Throwable>()) }
        assertEquals(1, later.size)
        runNextLater(); runNextLater() // tries 2 and 3 fail too
        assertEquals(1, messages.count { it.contains("closed for now") }, messages.toString())
        assertTrue(saves.isSaving(uuid))
        fixDatabase()
        runNextLater()
        assertEquals(6, db.balance(key, "gold"))
        assertFalse(saves.isSaving(uuid))
        assertTrue(later.isEmpty())
    }

    @Test
    fun `retries use the scheduler and never sleep or block a thread`() {
        collectLaterTasks()
        breakDatabase()
        stored["r"] = Receipts(PurseReceipt(9, mapOf("gold" to 6))).encode()
        val before = Thread.currentThread().id
        join(CoinJournal(ledger, { now }, startedAt = now))
        repeat(5) { runNextLater() }
        // every wait is a delayed task: after 3 quick tries the delay is 30 s, never a sleep
        assertTrue(later.single().first >= 600L)
        assertEquals(before, Thread.currentThread().id)
    }

    @Test
    fun `a player who quits stops the retries and frees the hold`() {
        collectLaterTasks()
        breakDatabase()
        stored["r"] = Receipts(PurseReceipt(9, mapOf("gold" to 6))).encode()
        join(CoinJournal(ledger, { now }, startedAt = now))
        assertTrue(saves.isSaving(uuid))
        listener.onQuit(mockk<org.bukkit.event.player.PlayerQuitEvent>(relaxed = true) { every { this@mockk.player } returns this@CoinRecoveryListenerTest.player })
        assertFalse(saves.isSaving(uuid))
        every { plugin.server.getPlayer(uuid) } returns null
        runNextLater()
        assertTrue(later.isEmpty())
        assertFalse(saves.isSaving(uuid))
    }

    @Test
    fun `shutdown frees every hold so that disabling does not wait for retries`() {
        collectLaterTasks()
        breakDatabase()
        stored["r"] = Receipts(PurseReceipt(9, mapOf("gold" to 6))).encode()
        join(CoinJournal(ledger, { now }, startedAt = now))
        assertFalse(saves.awaitIdle(20))
        listener.shutdown()
        assertTrue(saves.awaitIdle(20))
        runNextLater() // the scheduled task finds nothing to do
        assertFalse(saves.isSaving(uuid))
    }

    @Test
    fun `receipts written for another player are ignored and removed`() {
        db.setBalance(key, "gold", 1)
        stored["r"] = Receipts(PurseReceipt(9, mapOf("gold" to 50)), owner = UUID.randomUUID().toString()).encode()
        join(CoinJournal(ledger, { now }, startedAt = now))
        assertEquals(1, db.balance(key, "gold"), "a copied player file must not write another player's purse into this one")
        assertEquals(null, stored["r"])
    }

    @Test
    fun `receipts written for this player are applied`() {
        stored["r"] = Receipts(PurseReceipt(9, mapOf("gold" to 6)), owner = key).encode()
        join(CoinJournal(ledger, { now }, startedAt = now))
        assertEquals(6, db.balance(key, "gold"))
    }

    @Test
    fun `the cached currency is refreshed when a rebuilt mint raised its minted total`() {
        stored["r"] = Receipts(mints = listOf(MintReceipt(UUID.randomUUID(), "gold", 3, now))).encode()
        join(CoinJournal(ledger, { now }, startedAt = now))
        assertEquals(3, db.minted("gold"))
        verify(exactly = 1) { plugin.services.currencyService.refresh(com.dansplugins.currencies.currency.CurrencyId("gold")) }
    }

    @Test
    fun `players online when the plugin starts are checked too`() {
        stored["r"] = Receipts(PurseReceipt(3, mapOf("gold" to 2))).encode()
        every { plugin.coinJournal } returns CoinJournal(ledger, { now }, startedAt = now)
        listener.recoverOnlinePlayers()
        assertEquals(2, db.balance(key, "gold"))
    }
}
