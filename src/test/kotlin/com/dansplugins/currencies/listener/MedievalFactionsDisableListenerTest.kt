package com.dansplugins.currencies.listener

import com.dansplugins.currencies.Currencies
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.event.server.PluginDisableEvent
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Test

class MedievalFactionsDisableListenerTest {

    private val plugin = mockk<Currencies>(relaxed = true)
    private val listener = MedievalFactionsDisableListener(plugin)

    private fun disabled(name: String): PluginDisableEvent {
        val other = mockk<Plugin>()
        every { other.name } returns name
        return PluginDisableEvent(other)
    }

    @Test
    fun `disables Currencies when Medieval Factions is disabled while it runs`() {
        every { plugin.isEnabled } returns true

        listener.onPluginDisable(disabled("MedievalFactions"))

        verify { plugin.logger.severe(match<String> { it.startsWith("Medieval Factions was disabled") }) }
        verify { plugin.server.pluginManager.disablePlugin(plugin) }
    }

    @Test
    fun `does nothing when another plugin is disabled`() {
        every { plugin.isEnabled } returns true

        listener.onPluginDisable(disabled("Fiefs"))

        verify(exactly = 0) { plugin.server.pluginManager.disablePlugin(any()) }
    }

    /** On a stop or /reload Bukkit disables Currencies before Medieval Factions. */
    @Test
    fun `does nothing when Currencies is already disabled`() {
        every { plugin.isEnabled } returns false

        listener.onPluginDisable(disabled("MedievalFactions"))

        verify(exactly = 0) { plugin.server.pluginManager.disablePlugin(any()) }
    }
}
