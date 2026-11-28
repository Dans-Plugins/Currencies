package com.dansplugins.currencies.currency

import com.dansplugins.factionsystem.faction.MfFactionId
import com.dansplugins.factionsystem.failure.OptimisticLockingFailureException
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.UnsafeValues
import org.bukkit.inventory.ItemFactory
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ItemMeta
import org.jooq.ExecuteContext
import org.jooq.impl.DefaultExecuteListener
import org.jooq.impl.DefaultConfiguration
import org.jooq.impl.DefaultExecuteListenerProvider
import org.jooq.SQLDialect
import org.jooq.conf.Settings
import org.jooq.exception.DataAccessException
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * Characterizes the jOOQ currency repository against an embedded, in-memory H2 database built from
 * the plugin's own migration script, in the same MySQL compatibility mode and H2 dialect the
 * default `config.yml` uses. No network or external database is involved; each test gets a fresh
 * database.
 *
 * The item column goes through the real Bukkit object serialization. Only the two server lookups
 * that serialization makes are stubbed, and item meta is absent because it needs a real server.
 */
open class JooqCurrencyRepositoryTest {

    /** The jOOQ dialect statements are rendered in; see [JooqCurrencyRepositoryMySqlDialectTest]. */
    protected open val dialect: SQLDialect = SQLDialect.H2

    private val goldId = CurrencyId("gold")
    private val silverId = CurrencyId("silver")
    private val factionA = MfFactionId("faction-a")
    private val factionB = MfFactionId("faction-b")

    private lateinit var connection: Connection
    private lateinit var repository: JooqCurrencyRepository

    @BeforeEach
    fun setUp() {
        stubItemSerialization()
        // The connection is held for the whole test: an in-memory H2 database lives exactly as long
        // as its last open connection, so closing it in tearDown discards the database too.
        connection = DriverManager.getConnection(
            "jdbc:h2:mem:currency-${UUID.randomUUID()};MODE=MYSQL;DATABASE_TO_UPPER=false"
        )
        // The plugin's own migration script, applied directly rather than through Flyway: Flyway
        // logs at info through Medieval Factions' SLF4J binding on the test classpath, which needs
        // a Bukkit server that does not exist here.
        val migration = requireNotNull(javaClass.getResource(MIGRATION)) { "missing $MIGRATION" }.readText()
        connection.createStatement().use { statement ->
            migration.split(";").map(String::trim).filter(String::isNotEmpty).forEach(statement::execute)
        }
        // As in Currencies.initialize: jOOQ's one-time logo and tip go through that same SLF4J
        // binding, from a static initializer whose failure would poison jOOQ for the whole JVM.
        System.setProperty("org.jooq.no-logo", "true")
        System.setProperty("org.jooq.no-tips", "true")
        val dsl = DSL.using(connection, dialect, Settings().withRenderSchema(false))
        repository = JooqCurrencyRepository(dsl)
    }

    @AfterEach
    fun tearDown() {
        connection.close()
        unmockkStatic(Bukkit::class)
    }

    private fun stubItemSerialization() {
        val unsafe = mockk<UnsafeValues>()
        every { unsafe.dataVersion } returns 3120
        every { unsafe.getMaterial(any(), any()) } answers { Material.valueOf(firstArg()) }
        val itemFactory = mockk<ItemFactory>()
        every { itemFactory.getItemMeta(any()) } returns null
        every { itemFactory.equals(any<ItemMeta>(), any<ItemMeta>()) } answers { firstArg<Any?>() == secondArg<Any?>() }
        mockkStatic(Bukkit::class)
        every { Bukkit.getUnsafe() } returns unsafe
        every { Bukkit.getItemFactory() } returns itemFactory
    }

    private fun gold(version: Int = 0) = Currency(
        id = goldId,
        version = version,
        factionId = factionA,
        name = "Gold",
        item = ItemStack(Material.GOLD_INGOT)
    )

    @Test
    fun `a currency that was never stored is absent`() {
        assertNull(repository.getCurrency(goldId))
        assertTrue(repository.getCurrencies().isEmpty())
    }

    @Test
    fun `inserting a new currency stores it at version 1`() {
        val saved = repository.upsert(gold())

        assertEquals(gold(version = 1), saved)
        assertEquals(saved, repository.getCurrency(goldId))
    }

    @Test
    fun `an insert ignores the passed version and always starts at version 1`() {
        val saved = repository.upsert(gold(version = 7))

        assertEquals(1, saved.version)
    }

    @Test
    fun `every field of a currency is read back as it was stored`() {
        val currency = Currency(
            id = goldId,
            factionId = factionA,
            name = "Gold",
            description = "Struck in the capital",
            item = ItemStack(Material.EMERALD, 3),
            amount = 42,
            status = CurrencyStatus.RETIRED,
            legacyId = 17
        )

        assertEquals(currency.copy(version = 1), repository.upsert(currency))
    }

    @Test
    fun `a currency with no legacy ID reads back with none`() {
        repository.upsert(gold())

        assertNull(repository.getCurrency(goldId)?.legacyId)
    }

    @Test
    fun `updating with the current version replaces every field and bumps the version`() {
        val first = repository.upsert(gold())
        val changed = first.copy(
            factionId = factionB,
            name = "Royal Gold",
            description = "Reissued",
            item = ItemStack(Material.EMERALD),
            amount = 25,
            status = CurrencyStatus.RETIRED,
            legacyId = 3
        )

        val second = repository.upsert(changed)

        assertEquals(changed.copy(version = 2), second)
        assertEquals(second, repository.getCurrency(goldId))
    }

    @Test
    fun `updating with a stale version is rejected and leaves the stored currency untouched`() {
        val first = repository.upsert(gold())
        val second = repository.upsert(first.copy(amount = 25))

        // A second writer still holding version 1 must not overwrite the version-2 row.
        assertThrows<OptimisticLockingFailureException> {
            repository.upsert(first.copy(amount = 999))
        }

        assertEquals(second, repository.getCurrency(goldId))
    }

    @Test
    fun `an update with a version ahead of the stored one is rejected`() {
        val first = repository.upsert(gold())

        assertThrows<OptimisticLockingFailureException> {
            repository.upsert(first.copy(version = 5, amount = 999))
        }

        assertEquals(first, repository.getCurrency(goldId))
    }

    @Test
    fun `a name held by another currency is refused by the database and that currency is untouched`() {
        val first = repository.upsert(gold())

        assertThrows<DataAccessException> {
            repository.upsert(gold().copy(id = silverId))
        }

        assertNull(repository.getCurrency(silverId))
        assertEquals(first, repository.getCurrency(goldId))
    }

    @Test
    fun `currencies are listed across factions and looked up by their own ID`() {
        val gold = repository.upsert(gold())
        val silver = repository.upsert(gold().copy(id = silverId, factionId = factionB, name = "Silver"))

        assertEquals(setOf(gold, silver), repository.getCurrencies().toSet())
        assertEquals(2, repository.getCurrencies().size)
        assertEquals(gold, repository.getCurrency(goldId))
        assertEquals(silver, repository.getCurrency(silverId))
    }

    /**
     * A mint and a rename that both read version 1: the second to save is refused, so neither the
     * minted total nor the new name can be silently overwritten by the other's stale copy.
     */
    @Test
    fun `of two changes made from the same version exactly one is saved and the other is refused`() {
        val read = repository.upsert(gold())

        repository.upsert(read.copy(amount = 10))
        assertThrows<OptimisticLockingFailureException> { repository.upsert(read.copy(name = "Royal Gold")) }

        val stored = requireNotNull(repository.getCurrency(goldId))
        assertEquals(10, stored.amount)
        assertEquals("Gold", stored.name)
        assertEquals(2, stored.version)
    }

    @Test
    fun `inserting a currency whose id is already stored is refused as a conflict`() {
        val first = repository.upsert(gold())

        assertThrows<OptimisticLockingFailureException> {
            repository.upsert(gold().copy(name = "Other"))
        }

        assertEquals(first, repository.getCurrency(goldId))
    }

    @Test
    fun `the largest minted total an integer holds is stored and read back`() {
        val saved = repository.upsert(gold().copy(amount = Int.MAX_VALUE))

        assertEquals(Int.MAX_VALUE, repository.getCurrency(saved.id)?.amount)
    }

    /**
     * A version check folded into an upsert (`ON DUPLICATE KEY UPDATE col = CASE WHEN version = ?`
     * for MySQL and MariaDB) is not enough there: the MariaDB driver reports the rows such a
     * statement found, not changed, so a stale write counted as saved while changing nothing. H2
     * cannot reproduce that row count, so the statements themselves are checked: a stale write must
     * be a guarded `UPDATE` that matches no row, and no upsert statement may be issued at all.
     */
    @Test
    fun `a stale write is a guarded update and no upsert statement is ever issued`() {
        val statements = mutableListOf<String>()
        val capturing = JooqCurrencyRepository(
            DSL.using(
                DefaultConfiguration()
                    .set(connection)
                    .set(dialect)
                    .set(Settings().withRenderSchema(false))
                    .set(DefaultExecuteListenerProvider(object : DefaultExecuteListener() {
                        override fun executeStart(ctx: ExecuteContext) {
                            ctx.sql()?.let { statements += it.lowercase() }
                        }
                    }))
            )
        )
        val read = capturing.upsert(gold())
        capturing.upsert(read)

        assertThrows<OptimisticLockingFailureException> { capturing.upsert(read.copy(amount = 999)) }

        assertTrue(statements.none { "on duplicate key" in it || "merge into" in it || "on conflict" in it }, statements.joinToString("\n"))
        assertTrue(statements.any { it.startsWith("update") && "version" in it.substringAfter(" where ") }, statements.joinToString("\n"))
    }

    private companion object {
        const val MIGRATION = "/com/dansplugins/currencies/db/migration/V1__Initial_version.sql"
    }
}


/**
 * Every currency repository test again, with statements rendered for MySQL and MariaDB (run on H2
 * in its MySQL mode). The upsert this repository used before rendered differently for that dialect
 * and let a write from a stale version through as a silent no-op.
 */
class JooqCurrencyRepositoryMySqlDialectTest : JooqCurrencyRepositoryTest() {
    override val dialect: SQLDialect = SQLDialect.MYSQL
}
