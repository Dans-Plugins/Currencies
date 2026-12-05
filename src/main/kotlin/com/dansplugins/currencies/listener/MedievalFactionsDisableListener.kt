package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority.MONITOR
import org.bukkit.event.Listener
import org.bukkit.event.server.PluginDisableEvent

/**
 * Disables Currencies when Medieval Factions is disabled while Currencies is running, as a plugin
 * manager such as PlugMan does when it unloads or reloads Medieval Factions alone.
 *
 * Currencies holds the Medieval Factions instance it found at startup, and its factions, players,
 * permissions and (by default) database are all that instance's. Once it is disabled, every
 * command would work on closed services, so Currencies stops instead and says how to get it back.
 * On a server stop or `/reload` Bukkit disables Currencies first (it depends on Medieval
 * Factions), so this does nothing there.
 */
class MedievalFactionsDisableListener(private val plugin: Currencies) : Listener {

    @EventHandler(priority = MONITOR)
    fun onPluginDisable(event: PluginDisableEvent) {
        if (event.plugin.name != Currencies.MEDIEVAL_FACTIONS_PLUGIN_NAME || event.plugin === plugin) return
        if (!plugin.isEnabled) return
        plugin.logger.severe(
            "Medieval Factions was disabled, so Currencies is disabling too: it works on Medieval Factions' factions, " +
                "players and database. Once Medieval Factions is enabled again, enable Currencies (or restart the server)."
        )
        plugin.server.pluginManager.disablePlugin(plugin)
    }
}
