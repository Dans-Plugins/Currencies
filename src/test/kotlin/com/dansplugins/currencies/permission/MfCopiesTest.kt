package com.dansplugins.currencies.permission

import com.dansplugins.currencies.Currencies
import com.dansplugins.factionsystem.faction.MfFaction
import com.dansplugins.factionsystem.faction.role.MfFactionRole
import com.dansplugins.factionsystem.faction.role.MfFactionRoles
import com.dansplugins.factionsystem.player.MfPlayer
import com.dansplugins.factionsystem.player.MfPlayerId
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class MfCopiesTest {

    private val plugin = mockk<Currencies>(relaxed = true)

    private val owner = MfFactionRole(plugin = plugin.medievalFactions, name = "Owner", permissionsByName = mapOf("CHANGE_NAME" to true))
    private val faction = MfFaction(
        plugin = plugin.medievalFactions,
        name = "Faction",
        description = "A faction",
        prefix = "F",
        bonusPower = 2.5,
        defaultPermissionsByName = mapOf("CHANGE_NAME" to false),
        roles = MfFactionRoles(defaultRoleId = owner.id, roles = listOf(owner))
    )

    @Test
    fun `a faction copy replaces the default permissions and roles and keeps everything else`() {
        val member = MfFactionRole(plugin = plugin.medievalFactions, name = "Member")
        val roles = faction.roles.copy(roles = faction.roles + member)

        val copy = MfCopies.faction(faction, mapOf("MINT_CURRENCY(gold)" to false), roles)

        assertEquals(faction.copy(defaultPermissionsByName = mapOf("MINT_CURRENCY(gold)" to false), roles = roles), copy)
        assertEquals(faction.id, copy.id)
        assertEquals(faction.version, copy.version)
        assertEquals("A faction", copy.description)
        assertEquals(2.5, copy.bonusPower)
        assertSame(faction.flags, copy.flags)
    }

    @Test
    fun `a role copy replaces its permissions and keeps its id and name`() {
        val copy = MfCopies.role(owner, mapOf("MINT_CURRENCY(gold)" to true))

        assertEquals(owner.copy(permissionsByName = mapOf("MINT_CURRENCY(gold)" to true)), copy)
        assertEquals(owner.id, copy.id)
        assertEquals("Owner", copy.name)
    }

    @Test
    fun `a player copy replaces only the power`() {
        val player = MfPlayer(id = MfPlayerId("player"), name = "Minter", power = 10.0, powerAtLogout = 7.0, isBypassEnabled = true)

        val copy = MfCopies.player(player, 4.0)

        assertEquals(player.copy(power = 4.0), copy)
        assertEquals(7.0, copy.powerAtLogout)
        assertEquals(true, copy.isBypassEnabled)
    }

    /** As MfFactionRole is from Medieval Factions 11.1.0: one more property than Currencies was compiled against. */
    data class RoleWithPrefix(val id: String, val name: String, val permissionsByName: Map<String, Boolean?>, val prefix: String?)

    @Test
    fun `a data class with properties added since compilation is copied with them kept`() {
        val role = RoleWithPrefix("role", "Knight", emptyMap(), "&6[Knight]")

        val copy = MfCopies.copyReplacing(role) { types, args -> args[types.indexOf(Map::class.java)] = mapOf("MINT_CURRENCY(gold)" to true) }

        assertEquals(RoleWithPrefix("role", "Knight", mapOf("MINT_CURRENCY(gold)" to true), "&6[Knight]"), copy)
    }
}
