package com.dansplugins.currencies.balance

import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.factionsystem.failure.OptimisticLockingFailureException
import com.dansplugins.factionsystem.player.MfPlayerId
import org.jooq.ExecuteContext
import org.jooq.impl.DefaultExecuteListener
import org.jooq.impl.DefaultConfiguration
import org.jooq.impl.DefaultExecuteListenerProvider
import org.jooq.SQLDialect
import org.jooq.conf.Settings
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.h2.jdbcx.JdbcConnectionPool
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Characterizes the jOOQ balance repository against an embedded, in-memory H2 database built from
 * the plugin's own migration script, in the same MySQL compatibility mode and H2 dialect the
 * default `config.yml` uses. No network or external database is involved; each test gets a fresh
 * database.
 */
open class JooqBalanceRepositoryTest {

    /** The jOOQ dialect statements are rendered in; see [JooqBalanceRepositoryMySqlDialectTest]. */
    protected open val dialect: SQLDialect = SQLDialect.H2

    private val alice = MfPlayerId("alice")
    private val bob = MfPlayerId("bob")
    private val gold = CurrencyId("gold")
    private val silver = CurrencyId("silver")

    private lateinit var url: String
    private lateinit var connection: Connection
    private lateinit var repository: JooqBalanceRepository

    @BeforeEach
    fun setUp() {
        // The connection is held for the whole test: an in-memory H2 database lives exactly as long
        // as its last open connection, so closing it in tearDown discards the database too.
        url = "jdbc:h2:mem:balance-${UUID.randomUUID()};MODE=MYSQL;DATABASE_TO_UPPER=false"
        connection = DriverManager.getConnection(url)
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
        repository = JooqBalanceRepository(dsl)
    }

    @AfterEach
    fun tearDown() {
        connection.close()
    }

    @Test
    fun `a balance that was never stored is absent`() {
        assertNull(repository.getBalance(alice, gold))
        assertTrue(repository.getBalances(alice).isEmpty())
    }

    @Test
    fun `inserting a new balance stores it at version 1`() {
        val saved = repository.upsert(Balance(alice, gold, balance = 10))

        assertEquals(Balance(alice, gold, version = 1, balance = 10), saved)
        assertEquals(saved, repository.getBalance(alice, gold))
    }

    @Test
    fun `an insert ignores the passed version and always starts at version 1`() {
        val saved = repository.upsert(Balance(alice, gold, version = 7, balance = 10))

        assertEquals(1, saved.version)
    }

    @Test
    fun `updating with the current version replaces the balance and bumps the version`() {
        val first = repository.upsert(Balance(alice, gold, balance = 10))

        val second = repository.upsert(first.copy(balance = 25))

        assertEquals(Balance(alice, gold, version = 2, balance = 25), second)
        assertEquals(second, repository.getBalance(alice, gold))
    }

    @Test
    fun `updating with a stale version is rejected and leaves the stored balance untouched`() {
        val first = repository.upsert(Balance(alice, gold, balance = 10))
        repository.upsert(first.copy(balance = 25))

        // A second writer still holding version 1 must not overwrite the version-2 row.
        assertThrows<OptimisticLockingFailureException> {
            repository.upsert(first.copy(balance = 999))
        }

        assertEquals(Balance(alice, gold, version = 2, balance = 25), repository.getBalance(alice, gold))
    }

    @Test
    fun `an update with a version ahead of the stored one is rejected`() {
        repository.upsert(Balance(alice, gold, balance = 10))

        assertThrows<OptimisticLockingFailureException> {
            repository.upsert(Balance(alice, gold, version = 5, balance = 999))
        }

        assertEquals(10, repository.getBalance(alice, gold)?.balance)
    }

    @Test
    fun `balances are keyed by player and currency together`() {
        repository.upsert(Balance(alice, gold, balance = 10))
        repository.upsert(Balance(alice, silver, balance = 4))
        repository.upsert(Balance(bob, gold, balance = 3))

        assertEquals(10, repository.getBalance(alice, gold)?.balance)
        assertEquals(4, repository.getBalance(alice, silver)?.balance)
        assertEquals(3, repository.getBalance(bob, gold)?.balance)
        assertNull(repository.getBalance(bob, silver))
    }

    @Test
    fun `a player's balances are listed across currencies without other players' balances`() {
        repository.upsert(Balance(alice, gold, balance = 10))
        repository.upsert(Balance(alice, silver, balance = 4))
        repository.upsert(Balance(bob, gold, balance = 3))

        val balances = repository.getBalances(alice)

        assertEquals(
            setOf(Balance(alice, gold, version = 1, balance = 10), Balance(alice, silver, version = 1, balance = 4)),
            balances.toSet()
        )
        assertEquals(2, balances.size)
    }

    @Test
    fun `a zero balance is stored and read back rather than treated as absent`() {
        repository.upsert(Balance(alice, gold, balance = 0))

        assertEquals(0, repository.getBalance(alice, gold)?.balance)
    }

    /**
     * Two writers that both read version 1 race to save over it: exactly one wins and the other is
     * told it lost, rather than both reporting success while one write vanished.
     */
    @Test
    fun `of two writers holding the same version exactly one is saved and the other is refused`() {
        val read = repository.upsert(Balance(alice, gold, balance = 10))

        repository.upsert(read.copy(balance = 20))
        assertThrows<OptimisticLockingFailureException> { repository.upsert(read.copy(balance = 30)) }

        assertEquals(Balance(alice, gold, version = 2, balance = 20), repository.getBalance(alice, gold))
    }

    /**
     * Real concurrency over separate connections: each thread repeatedly reads the balance, adds one
     * and saves, retrying when refused. With working optimistic locking no increment is lost.
     */
    @Test
    fun `concurrent read-modify-write increments over separate connections lose nothing`() {
        repository.upsert(Balance(alice, gold, balance = 0))
        val pool = JdbcConnectionPool.create(url, "", "")
        try {
            val threads = 6
            val incrementsPerThread = 40
            val conflicts = AtomicInteger()
            val start = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(threads)
            val futures = (1..threads).map {
                executor.submit {
                    val repo = JooqBalanceRepository(DSL.using(pool, dialect, Settings().withRenderSchema(false)))
                    start.await()
                    repeat(incrementsPerThread) {
                        while (true) {
                            val current = requireNotNull(repo.getBalance(alice, gold))
                            try {
                                repo.upsert(current.copy(balance = current.balance + 1))
                                break
                            } catch (e: OptimisticLockingFailureException) {
                                conflicts.incrementAndGet()
                            }
                        }
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(60, TimeUnit.SECONDS) }
            executor.shutdown()

            val stored = requireNotNull(repository.getBalance(alice, gold))
            assertEquals(threads * incrementsPerThread, stored.balance)
            assertEquals(threads * incrementsPerThread + 1, stored.version)
        } finally {
            pool.dispose()
        }
    }

    /** Two first saves of one balance at once: one inserts it, the other is refused instead of failing with a raw SQL error. */
    @Test
    fun `an insert that loses the race to insert the same balance is refused as a conflict`() {
        repository.upsert(Balance(alice, gold, balance = 5))

        assertThrows<OptimisticLockingFailureException> {
            repository.upsert(Balance(alice, gold, version = 0, balance = 7))
        }

        assertEquals(5, repository.getBalance(alice, gold)?.balance)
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
        val capturing = JooqBalanceRepository(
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
        val read = capturing.upsert(Balance(alice, gold, balance = 10))
        capturing.upsert(read)

        assertThrows<OptimisticLockingFailureException> { capturing.upsert(read.copy(balance = 999)) }

        assertTrue(statements.none { "on duplicate key" in it || "merge into" in it || "on conflict" in it }, statements.joinToString("\n"))
        assertTrue(statements.any { it.startsWith("update") && "version" in it.substringAfter(" where ") }, statements.joinToString("\n"))
    }

    private companion object {
        const val MIGRATION = "/com/dansplugins/currencies/db/migration/V1__Initial_version.sql"
    }
}


/**
 * Every balance repository test again, with statements rendered for MySQL and MariaDB (run on H2 in
 * its MySQL mode). The upsert this repository used before rendered differently for that dialect
 * and let a write from a stale version through as a silent no-op.
 */
class JooqBalanceRepositoryMySqlDialectTest : JooqBalanceRepositoryTest() {
    override val dialect: SQLDialect = SQLDialect.MYSQL
}
