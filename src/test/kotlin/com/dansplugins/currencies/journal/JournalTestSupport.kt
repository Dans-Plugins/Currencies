package com.dansplugins.currencies.journal

import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.conf.Settings
import org.jooq.impl.DSL
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/** An in-memory H2 database built from the plugin's own migration scripts, in the default MySQL mode. */
class JournalTestDb(migrations: List<String> = ALL_MIGRATIONS) : AutoCloseable {
    val url = "jdbc:h2:mem:journal-${UUID.randomUUID()};MODE=MYSQL;DATABASE_TO_UPPER=false"
    val connection: Connection = DriverManager.getConnection(url)
    val dsl: DSLContext

    init {
        migrations.forEach { path ->
            val sql = requireNotNull(JournalTestDb::class.java.getResource(path)) { "missing $path" }.readText()
            connection.createStatement().use { st -> sql.split(";").map(String::trim).filter(String::isNotEmpty).forEach(st::execute) }
        }
        System.setProperty("org.jooq.no-logo", "true")
        System.setProperty("org.jooq.no-tips", "true")
        // Transactions log at debug through Medieval Factions' SLF4J binding, which needs a Bukkit server.
        org.jooq.tools.JooqLogger.globalThreshold(org.jooq.tools.JooqLogger.Level.WARN)
        dsl = DSL.using(connection, SQLDialect.H2, Settings().withRenderSchema(false))
    }

    fun addCurrency(id: String, amount: Int, status: String = "ACTIVE") {
        connection.prepareStatement(
            "insert into `currencies_currency`(`id`,`version`,`faction_id`,`name`,`description`,`item`,`amount`,`status`) values (?,?,?,?,?,?,?,?)"
        ).use {
            it.setString(1, id); it.setInt(2, 1); it.setString(3, "f"); it.setString(4, id); it.setString(5, ""); it.setBytes(6, ByteArray(1)); it.setInt(7, amount); it.setString(8, status)
            it.executeUpdate()
        }
    }

    fun setBalance(player: String, currency: String, balance: Int) {
        connection.prepareStatement("insert into `currencies_balance`(`player_id`,`currency_id`,`version`,`balance`) values (?,?,1,?)").use {
            it.setString(1, player); it.setString(2, currency); it.setInt(3, balance); it.executeUpdate()
        }
    }

    fun balance(player: String, currency: String): Int =
        connection.prepareStatement("select `balance` from `currencies_balance` where `player_id`=? and `currency_id`=?").use {
            it.setString(1, player); it.setString(2, currency)
            it.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    fun minted(currency: String): Int =
        connection.prepareStatement("select `amount` from `currencies_currency` where `id`=?").use {
            it.setString(1, currency)
            it.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }

    private val tables get() = listOf("currencies_currency", "currencies_balance", "currencies_purse_seq", "currencies_mint_op")

    /** Copies every row of every table, to put back with [restore]: a database that lost its last commits in a crash. */
    fun snapshot(): Map<String, List<List<Any?>>> = tables.associateWith { t ->
        connection.createStatement().use { st ->
            st.executeQuery("select * from `$t`").use { rs ->
                val n = rs.metaData.columnCount
                buildList { while (rs.next()) add((1..n).map { rs.getObject(it) }) }
            }
        }
    }

    fun restore(snapshot: Map<String, List<List<Any?>>>) {
        for (t in tables) {
            connection.createStatement().use { it.executeUpdate("delete from `$t`") }
            for (row in snapshot.getValue(t)) {
                connection.prepareStatement("insert into `$t` values (${row.joinToString(",") { "?" }})").use { ps ->
                    row.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
                    ps.executeUpdate()
                }
            }
        }
    }

    override fun close() = connection.close()

    companion object {
        const val V1 = "/com/dansplugins/currencies/db/migration/V1__Initial_version.sql"
        const val V2 = "/com/dansplugins/currencies/db/migration/V2__Coin_journal.sql"
        val ALL_MIGRATIONS = listOf(V1, V2)
    }
}

/** A player's data as the server holds it: what is in memory, and what the last save wrote to disk. */
class SimPlayer(initialInventory: Map<String, Int>) : ReceiptFile {
    var invMemory = initialInventory.toMutableMap()
    var invDisk = initialInventory.toMutableMap()
    var receiptsMemory = Receipts()
    var receiptsDisk = Receipts()

    override fun read() = receiptsMemory
    override fun write(receipts: Receipts) { receiptsMemory = receipts }
    override fun saveData() {
        invDisk = invMemory.toMutableMap()
        receiptsDisk = receiptsMemory
    }

    /** The server dies and starts again: memory is whatever the disk held. */
    fun restart() {
        invMemory = invDisk.toMutableMap()
        receiptsMemory = receiptsDisk
    }

    fun add(currency: String, n: Int) { invMemory[currency] = (invMemory[currency] ?: 0) + n }
}
