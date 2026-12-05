package com.dansplugins.currencies

import org.jooq.SQLDialect
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The `database.*` checks made at startup before any connection is opened. */
class CurrenciesDatabaseSettingsTest {

    @Test
    fun `the default dialect and other supported dialects are read, ignoring case and spaces`() {
        assertEquals(SQLDialect.H2, Currencies.parseDialect("H2"))
        assertEquals(SQLDialect.H2, Currencies.parseDialect(" h2 "))
        assertEquals(SQLDialect.MARIADB, Currencies.parseDialect("mariadb"))
        assertEquals(SQLDialect.MYSQL, Currencies.parseDialect("MySql"))
    }

    @Test
    fun `an absent or blank dialect keeps jOOQ's default as before`() {
        assertNull(Currencies.parseDialect(null))
        assertNull(Currencies.parseDialect("  "))
    }

    /** SQLDialect.valueOf used to throw a bare IllegalArgumentException, reported only as "could not be enabled". */
    @Test
    fun `an unknown dialect is refused with a message naming the values to use`() {
        val e = assertThrows<IllegalArgumentException> { Currencies.parseDialect("MSSQL") }
        assertTrue(e.message!!.contains("database.dialect"), e.message)
        assertTrue(e.message!!.contains("'MSSQL'"), e.message)
        assertTrue(e.message!!.contains("H2, MARIADB, MYSQL"), e.message)
    }

    @Test
    fun `a set JDBC URL is accepted and trimmed`() {
        val url = "jdbc:h2:./medieval_factions_db;AUTO_SERVER=true;MODE=MYSQL;DATABASE_TO_UPPER=false"
        assertEquals(url, Currencies.validateJdbcUrl(" $url "))
        assertEquals("jdbc:mariadb://localhost/mf", Currencies.validateJdbcUrl("jdbc:mariadb://localhost/mf"))
    }

    @Test
    fun `an absent or empty URL is refused with a message giving the default`() {
        for (raw in listOf(null, "", "   ")) {
            val e = assertThrows<IllegalArgumentException> { Currencies.validateJdbcUrl(raw) }
            assertTrue(e.message!!.contains("database.url in config.yml is empty"), e.message)
            assertTrue(e.message!!.contains("jdbc:h2:./medieval_factions_db"), e.message)
        }
    }

    @Test
    fun `a URL that is not a JDBC URL is refused`() {
        val e = assertThrows<IllegalArgumentException> { Currencies.validateJdbcUrl("localhost:3306/mf") }
        assertTrue(e.message!!.contains("must start with 'jdbc:'"), e.message)
    }
}
