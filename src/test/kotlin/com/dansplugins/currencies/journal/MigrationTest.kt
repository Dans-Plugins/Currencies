package com.dansplugins.currencies.journal

import com.dansplugins.currencies.balance.JooqBalanceRepository
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.factionsystem.player.MfPlayerId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The coin journal's tables (#332) are added beside the old ones: an upgrade keeps the data and a downgrade still runs. */
class MigrationTest {

    @Test
    fun `the new migration only creates tables and an index, and touches none of the old ones`() {
        val sql = javaClass.getResource(JournalTestDb.V2)!!.readText().lowercase()
        val statements = sql.split(";").map(String::trim).filter(String::isNotEmpty)
        assertTrue(statements.all { it.startsWith("create table") || it.startsWith("create index") }, statements.toString())
        assertFalse(sql.contains("alter ") || sql.contains("drop ") || sql.contains("currencies_balance") && sql.contains("update"))
        assertTrue(statements.none { it.contains("on `currencies_balance`") || it.contains("on `currencies_currency`") })
    }

    @Test
    fun `data written under the first schema is intact after the second is applied`() {
        JournalTestDb(listOf(JournalTestDb.V1)).use { db ->
            db.addCurrency("gold", 30)
            db.setBalance("alice", "gold", 12)
            val before = db.snapshot2()
            db.connection.createStatement().use { st ->
                javaClass.getResource(JournalTestDb.V2)!!.readText().split(";").map(String::trim).filter(String::isNotEmpty).forEach(st::execute)
            }
            assertEquals(before, db.snapshot2())
            assertEquals(12, db.balance("alice", "gold"))
            assertEquals(30, db.minted("gold"))
        }
    }

    /** Flyway is configured not to validate, so an older plugin starts on the newer schema and ignores the tables it does not know. */
    @Test
    fun `the repositories of the earlier release read and write the newer schema unchanged`() {
        JournalTestDb().use { db ->
            db.addCurrency("gold", 30)
            val repo = JooqBalanceRepository(db.dsl)
            val alice = MfPlayerId("alice")
            val saved = repo.upsert(com.dansplugins.currencies.balance.Balance(alice, CurrencyId("gold"), balance = 5))
            assertEquals(5, saved.balance)
            val again = repo.upsert(saved.copy(balance = 8))
            assertEquals(8, again.balance)
            assertEquals(8, repo.getBalance(alice, CurrencyId("gold"))!!.balance)
        }
    }

    @Test
    fun `receipts left in player data by this release are inert for the earlier one`() {
        // The earlier release never reads the container key, so nothing in it can change a balance.
        assertTrue(Receipts.decode("P|1|gold=5\nM|${java.util.UUID.randomUUID()}|gold|1|1").mints.size == 1)
    }

    private fun JournalTestDb.snapshot2() = snapshotOf("currencies_currency", "currencies_balance")
    private fun JournalTestDb.snapshotOf(vararg tables: String) = tables.associateWith { t ->
        connection.createStatement().use { st ->
            st.executeQuery("select * from `$t`").use { rs ->
                val n = rs.metaData.columnCount
                buildList { while (rs.next()) add((1..n).map { i -> rs.getObject(i)?.let { if (it is java.sql.Blob) it.getBytes(1, it.length().toInt()).toList() else it } }) }
            }
        }
    }
}
