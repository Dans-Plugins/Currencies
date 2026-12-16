package com.dansplugins.currencies.persistence

import io.mockk.mockk
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.logging.Log
import org.flywaydb.core.api.logging.LogCreator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.UUID

/** Flyway would otherwise log through Medieval Factions' SLF4J binding, which needs a Bukkit server. */
class QuietFlywayLog : LogCreator {
    override fun createLogger(clazz: Class<*>): Log = mockk(relaxed = true)
}

/** Starting on a history that a failed migration, or a newer release, left behind. */
class DatabaseMigrationTest {

    private val url = "jdbc:h2:mem:migration-${UUID.randomUUID()};MODE=MYSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1"
    private fun flyway() = Flyway.configure().dataSource(url, "", "")
        .locations("classpath:com/dansplugins/currencies/db/migration").table("currencies_schema_history")
        .baselineOnMigrate(true).baselineVersion("0").validateOnMigrate(false)
        .loggers(QuietFlywayLog::class.java.name).load()

    private fun sql(statement: String) = DriverManager.getConnection(url).use { c -> c.createStatement().use { it.execute(statement) } }
    private fun history() = DriverManager.getConnection(url).use { c ->
        c.createStatement().use { st ->
            st.executeQuery("select `version`, `type`, `success` from `currencies_schema_history` order by `installed_rank`").use { rs ->
                buildList { while (rs.next()) add("${rs.getString(1)} ${rs.getString(2)} ${rs.getBoolean(3)}") }
            }
        }
    }

    @Test
    fun `a migration that failed part way is run again`() {
        migrateDatabase(flyway())
        sql("update `currencies_schema_history` set `success` = false where `version` = '2'")
        sql("drop table `currencies_mint_op`")
        migrateDatabase(flyway())
        assertEquals(listOf("1 SQL true", "2 SQL true"), history().filter { "SQL" in it })
        sql("select * from `currencies_mint_op`")
    }

    @Test
    fun `the record of a newer release's migration survives a start of this one`() {
        migrateDatabase(flyway())
        sql(
            "insert into `currencies_schema_history`(`installed_rank`,`version`,`description`,`type`,`script`,`checksum`,`installed_by`,`execution_time`,`success`) " +
                "values (3,'99','later','SQL','V99__later.sql',1,'x',1,true)"
        )
        val before = history()
        migrateDatabase(flyway())
        assertEquals(before, history())
    }
}
