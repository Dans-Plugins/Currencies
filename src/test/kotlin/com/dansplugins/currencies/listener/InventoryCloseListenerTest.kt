package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.coinpurse.CoinpurseInventoryHolder
import com.dansplugins.currencies.coinpurse.CoinpurseSaves
import com.dansplugins.currencies.currency.Currency
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.journal.CoinJournal
import com.dansplugins.currencies.journal.CoinLedger
import com.dansplugins.currencies.journal.JournalTestDb
import com.dansplugins.currencies.journal.Receipts
import com.dansplugins.factionsystem.faction.MfFactionId
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.bukkit.ChatColor.RED
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.HumanEntity
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.logging.Level.SEVERE
import java.util.logging.Level.WARNING

/**
 * A coinpurse save is a receipt in the player's data and a saved player file (main thread), then a
 * database write (async), in that order (#332). The database here is a real in-memory H2 built from
 * the plugin's migrations; the server around it is mocked and runs every task as it is scheduled.
 */
class InventoryCloseListenerTest {

    private val goldItem = mockk<ItemStack>(relaxed = true)
    private val silverItem = mockk<ItemStack>(relaxed = true)
    private val gold = Currency(id = CurrencyId("gold"), factionId = MfFactionId("faction"), name = "Gold", item = goldItem)
    private val silver = Currency(id = CurrencyId("silver"), factionId = MfFactionId("faction"), name = "Silver", item = silverItem)

    private val db = JournalTestDb()
    private val journal = CoinJournal(CoinLedger(db.dsl))

    private val plugin = mockk<Currencies>(relaxed = true) {
        every { name } returns "currencies"
    }
    private val currencyService = plugin.services.currencyService
    private val listener = InventoryCloseListener(plugin)

    private val world = mockk<World>(relaxed = true)
    private val location = mockk<Location>(relaxed = true)
    private val playerUuid = UUID.randomUUID()
    private val playerKey = playerUuid.toString()

    /** The player's persistent data container, as a map: what the receipt is written to. */
    private val stored = mutableMapOf<String, String>()
    private val container = mockk<PersistentDataContainer>(relaxed = true) {
        every { get(any(), PersistentDataType.STRING) } answers { stored["receipts"] }
        every { set(any(), PersistentDataType.STRING, any<String>()) } answers { stored["receipts"] = thirdArg() }
        every { remove(any()) } answers { stored.remove("receipts"); Unit }
    }
    private val player = mockk<Player>(relaxed = true) {
        every { uniqueId } returns playerUuid
        every { world } returns this@InventoryCloseListenerTest.world
        every { location } returns this@InventoryCloseListenerTest.location
        every { persistentDataContainer } returns container
        every { isOnline } returns true
    }

    private val coinpurseSaves = CoinpurseSaves()
    private val scheduler = plugin.server.scheduler

    @BeforeEach
    fun runScheduledTasksInline() {
        db.addCurrency("gold", 100)
        db.addCurrency("silver", 100)
        every { plugin.isEnabled } returns true
        every { plugin.coinpurseSaves } returns coinpurseSaves
        every { plugin.coinJournal } returns journal
        every { plugin.server.getPlayer(playerUuid) } answers { if (player.isOnline) player else null }
        every { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) } answers {
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }
        every { plugin.server.scheduler.runTask(plugin, any<Runnable>()) } answers {
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }
        every { currencyService.currencies } returns listOf(gold, silver)
    }

    @AfterEach
    fun closeDatabase() = db.close()

    private fun coin(currencyItem: ItemStack, amount: Int) = mockk<ItemStack>(relaxed = true) {
        every { this@mockk.amount } returns amount
        every { currencyItem.isSimilar(this@mockk) } returns true
        every { clone() } returns this@mockk
    }

    private fun close(holder: InventoryHolder?, contents: List<ItemStack?>, closer: HumanEntity = player) {
        val inventory = mockk<Inventory>(relaxed = true) {
            every { this@mockk.holder } returns holder
            every { this@mockk.contents } returns contents.toTypedArray()
        }
        val event = mockk<InventoryCloseEvent>(relaxed = true) {
            every { this@mockk.inventory } returns inventory
            every { this@mockk.player } returns closer
        }
        listener.onInventoryClose(event)
    }

    private fun coinpurse() = mockk<CoinpurseInventoryHolder>(relaxed = true)

    private fun balance(currency: String) = db.balance(playerKey, currency)
    private fun receipts() = Receipts.decode(stored["receipts"])

    @Test
    fun `closing an inventory that is not a coinpurse saves nothing`() {
        close(mockk<InventoryHolder>(relaxed = true), listOf(coin(goldItem, 5)))
        assertEquals(0, balance("gold"))
        assertEquals(0L, journal.ledger.purseSeq(playerKey))
        verify(exactly = 0) { scheduler.runTaskAsynchronously(plugin, any<Runnable>()) }
        verify(exactly = 0) { player.saveData() }
    }

    @Test
    fun `a coinpurse closed by a non-player saves nothing`() {
        close(coinpurse(), listOf(coin(goldItem, 5)), closer = mockk<HumanEntity>(relaxed = true))
        assertEquals(0, balance("gold"))
    }

    @Test
    fun `each currency's balance is the sum of its stacks in the coinpurse`() {
        close(coinpurse(), listOf(coin(goldItem, 64), null, coin(goldItem, 6), coin(silverItem, 3)))
        assertEquals(70, balance("gold"))
        assertEquals(3, balance("silver"))
    }

    @Test
    fun `a currency absent from the coinpurse is saved with a zero balance`() {
        db.setBalance(playerKey, "silver", 9)
        close(coinpurse(), listOf(coin(goldItem, 12)))
        assertEquals(12, balance("gold"))
        assertEquals(0, balance("silver"))
    }

    @Test
    fun `an existing balance is replaced by what the coinpurse holds`() {
        db.setBalance(playerKey, "gold", 100)
        close(coinpurse(), listOf(coin(goldItem, 30)))
        assertEquals(30, balance("gold"))
    }

    @Test
    fun `items that are not a currency are dropped at the player's location`() {
        val dirt = mockk<ItemStack>(relaxed = true) {
            every { amount } returns 16
            every { clone() } returns this
        }
        close(coinpurse(), listOf(coin(goldItem, 2), dirt))
        verify(exactly = 1) { world.dropItem(location, dirt) }
        assertEquals(2, balance("gold"))
    }

    /** The core of #332: the receipt and the saved file come first, the balances after. */
    @Test
    fun `the receipt is recorded and the player's data saved before the balances are written`() {
        var balanceWhenSaved = -1
        var receiptWhenSaved: Receipts? = null
        every { player.saveData() } answers {
            balanceWhenSaved = balance("gold")
            receiptWhenSaved = receipts()
        }

        close(coinpurse(), listOf(coin(goldItem, 7)))

        assertEquals(0, balanceWhenSaved, "the balances were written before the player's data was saved")
        assertEquals(mapOf("gold" to 7, "silver" to 0), receiptWhenSaved!!.purse!!.totals)
        assertEquals(7, balance("gold"))
        assertEquals(receiptWhenSaved!!.purse!!.seq, journal.ledger.purseSeq(playerKey))
    }

    @Test
    fun `a failed write of the balances leaves the receipt, which the next join applies`() {
        db.connection.createStatement().use { it.execute("drop table `currencies_purse_seq`") }
        val messages = mutableListOf<String>()
        every { player.sendMessage(capture(messages)) } returns Unit
        val logged = mutableListOf<String>()
        every { plugin.logger.log(SEVERE, capture(logged), any<Throwable>()) } returns Unit

        close(coinpurse(), listOf(coin(goldItem, 3)))

        assertEquals(1, messages.size)
        assertTrue(messages.single().startsWith("${RED}Failed to save your coinpurse"), messages.single())
        assertTrue(logged.single().contains("stored at their next join"), logged.single())
        assertEquals(mapOf("gold" to 3, "silver" to 0), receipts().purse!!.totals)
    }

    /**
     * Without a crash: a coinpurse opened after a failed write would be filled from the old balance,
     * which still has the coins just taken out, and closing it would replace the receipt that has the right totals.
     */
    @Test
    fun `a failed write of the balances holds the coinpurse closed until a retry stores them`() {
        collectLater()
        db.setBalance(playerKey, "gold", 10)
        fun rename(from: String, to: String) = db.connection.createStatement().use { it.execute("alter table `$from` rename to `$to`") }
        rename("currencies_purse_seq", "away")

        close(coinpurse(), listOf(coin(goldItem, 3)))

        assertEquals(10, balance("gold"))
        assertTrue(coinpurseSaves.isSaving(playerUuid), "a coinpurse filled from the old balance would copy 7 coins")
        later.removeAt(0).run()
        assertTrue(coinpurseSaves.isSaving(playerUuid), "still failing, still closed")
        rename("away", "currencies_purse_seq")
        later.removeAt(0).run()
        assertEquals(3, balance("gold"))
        assertFalse(coinpurseSaves.isSaving(playerUuid))
        assertTrue(later.isEmpty())
    }

    @Test
    fun `a failed write ends its hold when the player leaves, and while the plugin disables`() {
        collectLater()
        db.connection.createStatement().use { it.execute("drop table `currencies_purse_seq`") }
        close(coinpurse(), listOf(coin(goldItem, 3)))
        every { player.isOnline } returns false
        later.removeAt(0).run()
        assertFalse(coinpurseSaves.isSaving(playerUuid), "the next join applies the receipt")

        every { plugin.isEnabled } returns false
        listener.saveNow(player, listOf(coin(goldItem, 4)))
        assertFalse(coinpurseSaves.isSaving(playerUuid), "disabling must not wait for a retry that cannot run")
        assertTrue(later.isEmpty())
    }

    @Test
    fun `the player is marked as saving until the balances are saved`() {
        var savingAfterClose = false
        every { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) } answers {
            savingAfterClose = coinpurseSaves.isSaving(playerUuid)
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }
        close(coinpurse(), listOf(coin(goldItem, 1)))
        assertTrue(savingAfterClose, "the save was not marked as pending when the coinpurse closed")
        assertFalse(coinpurseSaves.isSaving(playerUuid))
    }

    @Test
    fun `an exception before the receipt is recorded is reported and the pending save is cleared`() {
        val error = IllegalStateException("cache unavailable")
        every { currencyService.currencies } throws error
        val messages = mutableListOf<String>()
        every { player.sendMessage(capture(messages)) } returns Unit
        close(coinpurse(), listOf(coin(goldItem, 1)))
        assertEquals(listOf("${RED}Failed to save your coinpurse. The error has been logged for the server staff."), messages)
        verify { plugin.logger.log(SEVERE, any<String>(), error) }
        assertFalse(coinpurseSaves.isSaving(playerUuid))
        verify(exactly = 0) { scheduler.runTaskAsynchronously(plugin, any<Runnable>()) }
    }

    @Test
    fun `the player's data is saved on the main thread`() {
        close(coinpurse(), listOf(coin(goldItem, 7)))
        verify(exactly = 1) { player.saveData() }
    }

    @Test
    fun `the player's data is not saved for a player who has left, whose data was saved on quit`() {
        every { player.isOnline } returns false

        close(coinpurse(), listOf(coin(goldItem, 7)))

        verify(exactly = 0) { player.saveData() }
        assertEquals(7, balance("gold"))
    }

    @Test
    fun `the player's data is not saved from a stale Player after the player rejoined`() {
        every { plugin.server.getPlayer(playerUuid) } returns mockk<Player>(relaxed = true)

        close(coinpurse(), listOf(coin(goldItem, 7)))

        verify(exactly = 0) { player.saveData() }
        assertEquals(7, balance("gold"))
    }

    @Test
    fun `a coinpurse save the database refuses as older than one it holds is logged, not dropped silently`() {
        journal.ledger.applyPurse(playerKey, com.dansplugins.currencies.journal.PurseReceipt(Long.MAX_VALUE / 2, mapOf("gold" to 1)))
        close(coinpurse(), listOf(coin(goldItem, 7)))
        verify { plugin.logger.warning(match<String> { it.contains("was not stored") }) }
    }

    private val later = mutableListOf<Runnable>()

    private fun collectLater() {
        every { scheduler.runTaskLater(plugin, any<Runnable>(), any<Long>()) } answers { later += secondArg<Runnable>(); mockk(relaxed = true) }
    }

    @Test
    fun `a failure to save the player's data keeps the database as it was, holds the coinpurse closed, and retries`() {
        collectLater()
        var failing = true
        every { player.saveData() } answers { if (failing) throw IllegalStateException("disk full") }
        val messages = mutableListOf<String>()
        every { player.sendMessage(capture(messages)) } returns Unit

        close(coinpurse(), listOf(coin(goldItem, 7)))

        assertEquals(0, balance("gold"), "the database must not run ahead of the player file")
        assertTrue(coinpurseSaves.isSaving(playerUuid), "a coinpurse filled from the older balance would copy coins")
        assertEquals(1, messages.count { it.contains("could not save your player data") })
        verify { plugin.logger.log(SEVERE, any<String>(), any<Throwable>()) }

        failing = false
        later.removeAt(0).run()
        assertEquals(7, balance("gold"))
        assertFalse(coinpurseSaves.isSaving(playerUuid))
        assertTrue(later.isEmpty())
    }

    @Test
    fun `a save that Paper only logs is detected from the player file, which was not replaced`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        collectLater()
        val data = java.io.File(dir, "playerdata/$playerUuid.dat").also { it.parentFile.mkdirs(); it.writeText("old") }
        data.setLastModified(System.currentTimeMillis() - 60_000)
        every { world.worldFolder } returns dir
        every { plugin.server.worlds } returns listOf(world)
        var works = false
        every { player.saveData() } answers { if (works) { data.writeText("newer data"); data.setLastModified(System.currentTimeMillis()) } }

        close(coinpurse(), listOf(coin(goldItem, 4)))

        assertEquals(0, balance("gold"))
        assertTrue(coinpurseSaves.isSaving(playerUuid))
        works = true
        later.removeAt(0).run()
        assertEquals(4, balance("gold"))
        assertFalse(coinpurseSaves.isSaving(playerUuid))
    }

    @Test
    fun `a second failing save does not start a second retry or leak a hold`() {
        collectLater()
        every { player.saveData() } throws IllegalStateException("disk full")
        close(coinpurse(), listOf(coin(goldItem, 7)))
        close(coinpurse(), listOf(coin(goldItem, 8)))
        assertEquals(1, later.size)
        listener.shutdown()
        assertTrue(coinpurseSaves.awaitIdle(20), "disabling must not wait for retries")
    }

    /**
     * Live-tested: at shutdown Bukkit no longer passes this listener the close event, so
     * Currencies.onDisable reads each open coinpurse and saves it through saveNow, in place.
     */
    @Test
    fun `saveNow saves the given coinpurse contents in place and clears the pending save`() {
        val dirt = mockk<ItemStack>(relaxed = true) {
            every { amount } returns 1
            every { clone() } returns this
        }

        listener.saveNow(player, listOf(coin(goldItem, 3), coin(silverItem, 1), dirt))

        verify(exactly = 0) { scheduler.runTaskAsynchronously(plugin, any<Runnable>()) }
        verify(exactly = 0) { scheduler.runTask(plugin, any<Runnable>()) }
        verify(exactly = 1) { world.dropItem(location, dirt) }
        assertEquals(3, balance("gold"))
        assertEquals(1, balance("silver"))
        assertFalse(coinpurseSaves.isSaving(playerUuid))
    }

    @Test
    fun `a coinpurse closed while the plugin is disabling is saved without scheduling a task`() {
        every { plugin.isEnabled } returns false
        val dirt = mockk<ItemStack>(relaxed = true) {
            every { amount } returns 1
            every { clone() } returns this
        }
        close(coinpurse(), listOf(coin(goldItem, 7), dirt))
        verify(exactly = 0) { scheduler.runTaskAsynchronously(plugin, any<Runnable>()) }
        verify(exactly = 0) { scheduler.runTask(plugin, any<Runnable>()) }
        verify(exactly = 1) { world.dropItem(location, dirt) }
        assertEquals(7, balance("gold"))
    }

    @Test
    fun `the saved contents are copies taken when the coinpurse closed`() {
        val live = mockk<ItemStack>(relaxed = true)
        val copy = coin(goldItem, 9)
        every { live.clone() } returns copy
        close(coinpurse(), listOf(live))
        verify { live.clone() }
        assertEquals(9, balance("gold"))
    }

    @Test
    fun `saveOpen saves an open coinpurse's contents and the player's data without dropping anything`() {
        val dirt = mockk<ItemStack>(relaxed = true) {
            every { amount } returns 1
            every { clone() } returns this
        }

        listener.saveOpen(player, listOf(coin(goldItem, 6), dirt))

        verify(exactly = 0) { world.dropItem(any(), any()) }
        assertEquals(6, balance("gold"))
        verify(exactly = 1) { player.saveData() }
        assertFalse(coinpurseSaves.isSaving(playerUuid))
    }

    /**
     * A save of the open coinpurse and the save when it closes run on async threads and may land in
     * either order. Each writes a total, so an older snapshot landing last would put back coins the
     * player had since taken out.
     */
    @Test
    fun `an older snapshot that lands after a newer one is not written`() {
        val asyncTasks = mutableListOf<Runnable>()
        every { plugin.server.scheduler.runTaskAsynchronously(plugin, any<Runnable>()) } answers {
            asyncTasks += secondArg<Runnable>()
            mockk(relaxed = true)
        }

        listener.saveOpen(player, listOf(coin(goldItem, 10)))
        close(coinpurse(), listOf(coin(goldItem, 4)))
        assertTrue(coinpurseSaves.isSaving(playerUuid))

        asyncTasks[1].run() // the close, taken last, lands first
        asyncTasks[0].run()

        assertEquals(4, balance("gold"))
        assertFalse(coinpurseSaves.isSaving(playerUuid))
    }

    @Test
    fun `a failing save of the open coinpurse tells the player once until it closes`() {
        db.connection.createStatement().use { it.execute("drop table `currencies_purse_seq`") }
        val messages = mutableListOf<String>()
        every { player.sendMessage(capture(messages)) } returns Unit

        listener.saveOpen(player, listOf(coin(goldItem, 1)))
        listener.saveOpen(player, listOf(coin(goldItem, 2)))
        listener.saveOpen(player, listOf(coin(goldItem, 3)))
        assertEquals(1, messages.size)

        // The close save always tells the player, and a coinpurse opened later is told again.
        close(coinpurse(), listOf(coin(goldItem, 4)))
        assertEquals(2, messages.size)
        listener.saveOpen(player, listOf(coin(goldItem, 5)))
        assertEquals(3, messages.size)
    }

    @Test
    fun `every save carries a number larger than the one before`() {
        listener.saveOpen(player, listOf(coin(goldItem, 1)))
        val first = journal.ledger.purseSeq(playerKey)
        listener.saveOpen(player, listOf(coin(goldItem, 2)))
        assertNotNull(receipts().purse)
        assertTrue(journal.ledger.purseSeq(playerKey) > first)
        assertEquals(2, balance("gold"))
    }

    // ---- real disks (run by hand: see scripts/crash/real-disk-test.sh) -----------------------

    /** What Paper's saveData does: write a temporary file, then move it over the player file. A failure is logged, never thrown. */
    private fun paperSave(file: java.io.File, content: String) {
        try {
            val tmp = java.io.File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(content)
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.io.IOException) {
            // logged by the server; the caller sees a normal return
        }
    }

    private fun remount(dir: java.io.File, mode: String) {
        val p = ProcessBuilder("mount", "-o", "remount,$mode", dir.path).redirectErrorStream(true).start()
        assertEquals(0, p.waitFor(), p.inputStream.readBytes().decodeToString())
    }

    private fun onRealDisk(dir: java.io.File, save: (java.io.File) -> Unit): java.io.File {
        val data = java.io.File(dir, "playerdata/$playerUuid.dat").also { it.parentFile.mkdirs(); it.writeText("old inventory") }
        data.setLastModified(System.currentTimeMillis() - 60_000)
        every { world.worldFolder } returns dir
        every { plugin.server.worlds } returns listOf(world)
        every { player.saveData() } answers { save(data) }
        return data
    }

    @Test
    fun `on a full disk no coin is copied or lost, the coinpurse stays closed, and it recovers once there is room`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CS_FULL_DIR") != null, "needs the full tmpfs from the real-disk script")
        val dir = java.io.File(System.getenv("CS_FULL_DIR")) // a tiny tmpfs, already full except for the player file
        collectLater()
        val data = onRealDisk(dir) { paperSave(it, "inventory with 7 coins".repeat(200)) }
        val filler = java.io.File(dir, "filler")
        try { java.io.FileOutputStream(filler).use { out -> val block = ByteArray(4096); while (true) out.write(block) } } catch (e: java.io.IOException) { /* full */ }
        assertTrue(runCatching { java.io.File(dir, "probe").writeText("x".repeat(100_000)) }.isFailure, "the disk must be full")
        java.io.File(dir, "probe").delete().also { /* a partial probe is removed so that only the filler holds the space */ }
        val messages = mutableListOf<String>()
        every { player.sendMessage(capture(messages)) } returns Unit

        close(coinpurse(), listOf(coin(goldItem, 7)))

        assertEquals("old inventory", data.readText(), "the disk still holds the older inventory")
        assertEquals(0, balance("gold"), "and the database agrees with it: a crash now copies and loses nothing")
        assertTrue(coinpurseSaves.isSaving(playerUuid))
        assertEquals(1, messages.count { it.contains("could not save your player data") }, messages.toString())

        later.removeAt(0).run() // five seconds on, still full: another try, no database write
        assertEquals(0, balance("gold"))
        assertEquals(1, later.size)

        filler.delete()
        later.removeAt(0).run()
        assertTrue(data.readText().startsWith("inventory with 7 coins"))
        assertEquals(7, balance("gold"))
        assertFalse(coinpurseSaves.isSaving(playerUuid))
    }

    @Test
    fun `on a read-only disk no coin is copied or lost and the coinpurse stays closed`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CS_RO_DIR") != null, "needs the read-only tmpfs from the real-disk script")
        val dir = java.io.File(System.getenv("CS_RO_DIR")) // a tmpfs mounted read-only, holding playerdata/<uuid>.dat
        collectLater()
        val data = java.io.File(dir, "playerdata/$playerUuid.dat").also { it.parentFile.mkdirs(); it.writeText("old inventory") }
        data.setLastModified(System.currentTimeMillis() - 60_000)
        remount(dir, "ro")
        every { world.worldFolder } returns dir
        every { plugin.server.worlds } returns listOf(world)
        every { player.saveData() } answers { paperSave(data, "inventory with 7 coins") }

        try {
            close(coinpurse(), listOf(coin(goldItem, 7)))

            assertEquals("old inventory", data.readText())
            assertEquals(0, balance("gold"))
            assertTrue(coinpurseSaves.isSaving(playerUuid))
            assertEquals(1, later.size, "retried every five seconds")
            later.removeAt(0).run()
            assertEquals(0, balance("gold"))
            assertEquals(1, later.size)
        } finally {
            remount(dir, "rw")
        }
    }
}
