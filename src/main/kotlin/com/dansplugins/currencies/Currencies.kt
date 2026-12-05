package com.dansplugins.currencies

import com.dansplugins.currencies.balance.BalanceService
import com.dansplugins.currencies.balance.JooqBalanceRepository
import com.dansplugins.currencies.coinpurse.CoinpurseInventoryHolder
import com.dansplugins.currencies.coinpurse.CoinpurseSaves
import com.dansplugins.currencies.coinpurse.hasCoinpurseOpen
import com.dansplugins.currencies.command.coinpurse.CoinpurseCommand
import com.dansplugins.currencies.command.currency.CurrencyCommand
import com.dansplugins.currencies.compat.MedievalFactionsCompatibility
import com.dansplugins.currencies.config.CurrenciesConfig
import com.dansplugins.currencies.currency.CurrencyService
import com.dansplugins.currencies.currency.JooqCurrencyRepository
import com.dansplugins.currencies.listener.*
import com.dansplugins.currencies.permission.CurrenciesFactionPermissions
import com.dansplugins.currencies.permission.CurrencyPermissionRepair
import com.dansplugins.currencies.permission.MfCopies
import com.dansplugins.currencies.service.Services
import com.dansplugins.currencies.trace.TraceClient
import com.dansplugins.currencies.trace.TraceReportingCommand
import com.dansplugins.currencies.trace.UsageReportingConfig
import com.dansplugins.currencies.trace.UsageReportingSetting
import com.dansplugins.factionsystem.MedievalFactions
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.forkhandles.result4k.onFailure
import org.bstats.bukkit.Metrics
import org.bukkit.plugin.java.JavaPlugin
import org.flywaydb.core.Flyway
import org.jooq.SQLDialect
import org.jooq.conf.Settings
import org.jooq.impl.DSL
import preponderous.ponder.minecraft.bukkit.plugin.registerListeners
import java.io.File
import java.util.logging.Level.SEVERE

class Currencies : JavaPlugin() {

    lateinit var medievalFactions: MedievalFactions

    private var dataSource: HikariDataSource? = null

    lateinit var factionPermissions: CurrenciesFactionPermissions
    lateinit var services: Services

    /**
     * The currency service while this plugin is enabled and set up, otherwise null. The faction
     * permission types Currencies registers stay in Medieval Factions after Currencies is disabled
     * or reloaded on its own (Medieval Factions cannot unregister them), and Medieval Factions may
     * ask them about permissions before [services] is set or after an enable failed part-way, so
     * they go through this rather than [services].
     */
    val currencyServiceIfReady: CurrencyService?
        get() = if (isEnabled && ::services.isInitialized) services.currencyService else null

    /** Players whose closed coinpurse is still being saved; see [CoinpurseSaves]. */
    val coinpurseSaves = CoinpurseSaves()

    // A no-op until the config has been read, so a command arriving before
    // onEnable() finishes has something safe to report to.
    private var trace: TraceClient = TraceClient.disabled()

    override fun onEnable() {
        saveDefaultConfig()
        config.options().copyDefaults(true)
        config.set("version", description.version)
        saveConfig()

        Metrics(this, 12810)

        // usage reporting: one event now, one per command; see config.yml. The
        // copyDefaults + saveConfig above normally put the usage-reporting block
        // on disk (not over a config.yml that cannot be parsed, which leaves
        // reporting off); the server-wide plugins/trace/config.yml and the
        // environment get the last word.
        val usageReporting = UsageReportingConfig.read(config, File(dataFolder, "config.yml"))
        trace = TraceClient.builder(usageReporting.endpoint, name, description.version)
            .key(usageReporting.key)
            .enabled(usageReporting.enabled)
            .serverWideConfig(dataFolder.parentFile)
            .logger(logger)
            .build()
        logger.info(UsageReportingConfig.startupNotice(name, usageReporting.endpoint, trace.disabledReason()))
        trace.report("startup")

        if (!initializeMedievalFactions()) {
            isEnabled = false
            return
        }

        CurrenciesConfig.problems(config).forEach { logger.warning("config.yml: $it") }

        Class.forName("org.h2.Driver")
        val hikariConfig = HikariConfig()
        hikariConfig.jdbcUrl = hardenJdbcUrl(config.getString("database.url") ?: "")
        val databaseUsername = config.getString("database.username")
        if (databaseUsername != null) {
            hikariConfig.username = databaseUsername
        }
        val databasePassword = config.getString("database.password")
        if (databasePassword != null) {
            hikariConfig.password = databasePassword
        }
        val dataSource = HikariDataSource(hikariConfig)
        this.dataSource = dataSource
        try {
            initialize(dataSource)
        } catch (e: Exception) {
            // The database is shared with Medieval Factions. A pool left open past a failed
            // enable is a connection nobody closes, which keeps that database from closing
            // cleanly at shutdown — so the pool goes with the failure, before the plugin does.
            logger.log(SEVERE, "Currencies could not be enabled: ${e.message}", e)
            closeDataSource()
            isEnabled = false
        } catch (e: LinkageError) {
            // NoSuchMethodError, NoClassDefFoundError and the like: a Medieval Factions API this
            // build of Currencies was linked against is not in the running Medieval Factions.
            logger.log(SEVERE, linkageFailureMessage(e), e)
            closeDataSource()
            isEnabled = false
        }
    }

    /**
     * Every save of `config.yml` goes through here, so none of them can lose the operator's
     * settings, usage-reporting opt-out included:
     * - A file that cannot be parsed is never overwritten. Bukkit loads it as empty, so the
     *   startup save would otherwise replace it with the bundled defaults (`enabled: true`).
     * - `usage-reporting.enabled: false` on disk is carried into the loaded config first, so a
     *   stale copy cannot overwrite an opt-out written while the server was running.
     */
    override fun saveConfig() {
        val configFile = File(dataFolder, "config.yml")
        if (UsageReportingSetting.isUnparseable(configFile)) {
            logger.severe(
                "config.yml could not be read, so it was not overwritten. Fix the YAML error in it and restart; " +
                    "until then the defaults are used, and usage reporting is off."
            )
            return
        }
        UsageReportingSetting.keepOptOutFromDisk(config, configFile)
        super.saveConfig()
    }

    private fun initialize(dataSource: HikariDataSource) {
        val oldClassLoader = Thread.currentThread().contextClassLoader
        Thread.currentThread().contextClassLoader = classLoader
        val flyway = Flyway.configure()
            .dataSource(dataSource)
            .locations("classpath:com/dansplugins/currencies/db/migration")
            .table("currencies_schema_history")
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .validateOnMigrate(false)
            .load()
        flyway.migrate()
        Thread.currentThread().contextClassLoader = oldClassLoader

        System.setProperty("org.jooq.no-logo", "true")
        System.setProperty("org.jooq.no-tips", "true")

        val dialect = config.getString("database.dialect")?.let(SQLDialect::valueOf)
        val jooqSettings = Settings().withRenderSchema(false)
        val dsl = DSL.using(
            dataSource,
            dialect,
            jooqSettings
        )

        val currencyRepository = JooqCurrencyRepository(dsl)
        val balanceRepository = JooqBalanceRepository(dsl)

        val currencyService = CurrencyService(this, currencyRepository)
        val balanceService = BalanceService(this, balanceRepository)

        services = Services(
            currencyService,
            balanceService
        )

        // Registered once the services they read are set; see currencyServiceIfReady.
        factionPermissions = CurrenciesFactionPermissions(this)

        val factionService = medievalFactions.services.factionService
        logger.info("Adding Currencies faction permissions to existing factions...")
        var factionsUpdated = 0
        factionService.factions.forEach { faction ->
            if (!faction.defaultPermissions.containsKey(factionPermissions.createCurrency)) {
                factionService.save(
                    MfCopies.faction(faction,
                        defaultPermissionsByName = faction.defaultPermissionsByName + mapOf(
                            medievalFactions.factionPermissions.setRolePermission(factionPermissions.createCurrency).name to false,
                            factionPermissions.createCurrency.name to false
                        ),
                        roles = faction.roles.copy(roles = faction.roles.map { role ->
                            val permissionsToAdd = buildMap {
                                if (role.hasPermission(faction, medievalFactions.factionPermissions.setRolePermission(
                                        medievalFactions.factionPermissions.setRolePermission(
                                            medievalFactions.factionPermissions.changeName
                                        )
                                    ))) {
                                    put(medievalFactions.factionPermissions.setRolePermission(
                                        medievalFactions.factionPermissions.setRolePermission(
                                            factionPermissions.createCurrency
                                        )
                                    ).name, true)
                                }
                                if (role.hasPermission(faction, medievalFactions.factionPermissions.setRolePermission(medievalFactions.factionPermissions.changeName))) {
                                    put(medievalFactions.factionPermissions.setRolePermission(factionPermissions.createCurrency).name, true)
                                }
                                if (role.hasPermission(faction, medievalFactions.factionPermissions.changeName)) {
                                    put(factionPermissions.createCurrency.name, true)
                                }
                            }
                            MfCopies.role(role, permissionsByName = role.permissionsByName + permissionsToAdd)
                        })
                    )
                ).onFailure {
                    logger.log(SEVERE, "Failed to save faction: ${it.reason.message}", it.reason.cause)
                    return@forEach
                }
                factionsUpdated++
            }
        }
        logger.info("Added Currencies faction permissions to $factionsUpdated factions.")

        CurrencyPermissionRepair(this).run()

        registerListeners(
            MedievalFactionsDisableListener(this),
            BlockPlaceListener(this),
            CoinNameRefreshListener(this),
            CoinUseListener(this),
            FactionCreateListener(this),
            FactionDisbandListener(this),
            InventoryClickListener(this),
            InventoryCloseListener(this),
            InventoryDragListener(this),
            InventoryMoveItemListener(this),
            PrepareAnvilListener(this),
            PrepareItemCraftListener(this)
        )

        getCommand("coinpurse")?.setExecutor(TraceReportingCommand(trace, CoinpurseCommand(this)))
        getCommand("currency")?.setExecutor(TraceReportingCommand(trace, CurrencyCommand(this)))
    }

    override fun onDisable() {
        trace.close()
        closeOpenCoinpurses()
        closeDataSource()
    }

    /**
     * Closes every coinpurse still open, so its contents are saved (synchronously, since no task
     * can be scheduled while disabling) before the connection pool goes. Otherwise coins taken out
     * of an open coinpurse would be kept while the stored balance still counted them.
     */
    private fun closeOpenCoinpurses() {
        if (dataSource == null) return
        try {
            server.onlinePlayers
                .filter { hasCoinpurseOpen(it) }
                .forEach { it.closeInventory() }
        } catch (e: Exception) {
            logger.log(SEVERE, "Failed to close open coinpurses: ${e.message}", e)
        }
    }

    /**
     * Closes the connection pool while this plugin's classloader is still loaded. The H2
     * database file is Medieval Factions' as well; a connection of ours left open at
     * shutdown is what stops it from being closed cleanly (#219).
     */
    private fun closeDataSource() {
        val ds = dataSource ?: return
        dataSource = null
        try {
            logger.info("Closing database connection...")
            ds.close()
            logger.info("Database connection closed")
        } catch (e: Exception) {
            logger.log(SEVERE, "Failed to close the database connection: ${e.message}", e)
        }
    }

    companion object {
        const val MEDIEVAL_FACTIONS_PLUGIN_NAME = "MedievalFactions"

        private const val H2_PREFIX = "jdbc:h2:"
        private const val CLOSE_ON_EXIT_SETTING = "DB_CLOSE_ON_EXIT"
        private val AUTO_SERVER_ON = Regex(";\\s*AUTO_SERVER\\s*=\\s*TRUE\\s*(;|$)", RegexOption.IGNORE_CASE)

        /**
         * For embedded H2, appends `;DB_CLOSE_ON_EXIT=FALSE` unless the operator set the
         * setting, so H2 registers no JVM shutdown hook for a database this plugin shares
         * with Medieval Factions: such a hook runs after Bukkit has unloaded both plugins'
         * classloaders and fails there, leaving the store unflushed with a `*.trace.db`
         * beside it. The pool is closed explicitly in `onDisable` instead. H2 refuses the
         * setting together with `AUTO_SERVER=TRUE` (50100) — which the default URL uses so the
         * file can be shared — so such a URL, like every non-H2 URL, is returned unchanged.
         */
        fun hardenJdbcUrl(url: String): String {
            if (!url.startsWith(H2_PREFIX, ignoreCase = true)) return url
            if (url.contains(CLOSE_ON_EXIT_SETTING, ignoreCase = true)) return url
            if (AUTO_SERVER_ON.containsMatchIn(url)) return url
            return "$url;$CLOSE_ON_EXIT_SETTING=FALSE"
        }
    }

    /** What a [LinkageError] from the Medieval Factions API is logged as. */
    internal fun linkageFailureMessage(e: LinkageError): String {
        val mfVersion = server.pluginManager.getPlugin(MEDIEVAL_FACTIONS_PLUGIN_NAME)?.description?.version ?: "unknown"
        return "Currencies ${description.version} could not be enabled: it is not compatible with the installed " +
            "Medieval Factions $mfVersion (${e.javaClass.simpleName}: ${e.message}). Look for a Currencies update, " +
            "or report this at https://github.com/Dans-Plugins/Currencies/issues with both versions."
    }

    /**
     * Finds Medieval Factions and checks that Currencies can run on it, logging why not when it
     * cannot. `depend: [MedievalFactions]` in `plugin.yml` keeps Bukkit from loading Currencies at
     * all without it, but Medieval Factions can still have failed its own startup (and disabled
     * itself), be a version Currencies cannot use, or be a different plugin of the same name.
     */
    private fun initializeMedievalFactions(): Boolean {
        val medievalFactionsPlugin = server.pluginManager.getPlugin(MEDIEVAL_FACTIONS_PLUGIN_NAME)
        if (medievalFactionsPlugin == null) {
            logger.severe(
                "Currencies needs Medieval Factions, which is not installed. Install it from " +
                    "https://github.com/Dans-Plugins/Medieval-Factions/releases and restart the server. Currencies is disabled."
            )
            return false
        }
        val mfVersion = medievalFactionsPlugin.description.version
        if (!medievalFactionsPlugin.isEnabled) {
            logger.severe(
                "Medieval Factions $mfVersion is installed but not enabled, most likely because it failed to start " +
                    "(its errors are earlier in the log). Currencies is disabled until Medieval Factions starts."
            )
            return false
        }
        when (val verdict = MedievalFactionsCompatibility.check(mfVersion)) {
            is MedievalFactionsCompatibility.Verdict.Unsupported -> {
                logger.severe("${verdict.reason} Currencies is disabled.")
                return false
            }
            is MedievalFactionsCompatibility.Verdict.Untested -> logger.warning(verdict.reason)
            MedievalFactionsCompatibility.Verdict.Supported -> Unit
        }

        val medievalFactions = try {
            medievalFactionsPlugin as? MedievalFactions
        } catch (e: LinkageError) {
            logger.log(SEVERE, linkageFailureMessage(e), e)
            return false
        }
        if (medievalFactions == null) {
            logger.severe(
                "The plugin named MedievalFactions (${medievalFactionsPlugin.javaClass.name}, version $mfVersion) " +
                    "is not Medieval Factions 5 or later. Currencies is disabled."
            )
            return false
        }

        this.medievalFactions = medievalFactions
        logger.info("Using Medieval Factions $mfVersion.")
        return true
    }

}
