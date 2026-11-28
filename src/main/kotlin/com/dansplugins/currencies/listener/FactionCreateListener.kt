package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.permission.MfCopies
import com.dansplugins.factionsystem.event.faction.FactionCreateEvent
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import java.util.logging.Level.SEVERE

class FactionCreateListener(private val plugin: Currencies) : Listener {

    /**
     * Adds the Currencies permissions to a faction as it is created. Anything thrown here (such as
     * a NoSuchMethodError or an "Unsupported Medieval Factions version" from [MfCopies] on a
     * Medieval Factions release whose data classes changed shape) is logged with what it means and
     * the faction is created without them, rather than surfacing as "Could not pass event
     * FactionCreateEvent". The startup permission check adds them on the next start.
     */
    @EventHandler
    fun onFactionCreate(event: FactionCreateEvent) {
        try {
            addCurrencyPermissions(event)
        } catch (e: Exception) {
            logFailure(event, e)
        } catch (e: LinkageError) {
            logFailure(event, e)
        }
    }

    private fun logFailure(event: FactionCreateEvent, e: Throwable) {
        val mfVersion = plugin.server.pluginManager.getPlugin(Currencies.MEDIEVAL_FACTIONS_PLUGIN_NAME)?.description?.version ?: "unknown"
        plugin.logger.log(
            SEVERE,
            "Could not add the Currencies permissions to the new faction ${event.faction.name} on Medieval Factions $mfVersion " +
                "(${e.javaClass.simpleName}: ${e.message}). The faction was created without them; they are added " +
                "when the server next starts. If this repeats, look for a Currencies update.",
            e
        )
    }

    private fun addCurrencyPermissions(event: FactionCreateEvent) {
        val medievalFactions = plugin.medievalFactions
        val medievalFactionsPermissions = medievalFactions.factionPermissions
        val currenciesPermissions = plugin.factionPermissions
        event.faction = MfCopies.faction(event.faction,
            defaultPermissionsByName = event.faction.defaultPermissionsByName + mapOf(
                medievalFactionsPermissions.setRolePermission(currenciesPermissions.createCurrency).name to false,
                currenciesPermissions.createCurrency.name to false
            ),
            roles = event.faction.roles.copy(roles = event.faction.roles.map { role ->
                val permissionsToAdd = buildMap {
                    if (role.hasPermission(event.faction, medievalFactionsPermissions.setRolePermission(
                            medievalFactionsPermissions.setRolePermission(
                                medievalFactionsPermissions.changeName
                            )
                    ))) {
                        put(medievalFactionsPermissions.setRolePermission(
                            medievalFactionsPermissions.setRolePermission(
                                currenciesPermissions.createCurrency
                            )
                        ).name, true)
                    }
                    if (role.hasPermission(event.faction, medievalFactionsPermissions.setRolePermission(
                            medievalFactionsPermissions.changeName))) {
                        put(medievalFactionsPermissions.setRolePermission(currenciesPermissions.createCurrency).name, true)
                    }
                    if (role.hasPermission(event.faction, medievalFactionsPermissions.changeName)) {
                        put(currenciesPermissions.createCurrency.name, true)
                    }
                }
                MfCopies.role(role, permissionsByName = role.permissionsByName + permissionsToAdd)
            })
        )
    }

}