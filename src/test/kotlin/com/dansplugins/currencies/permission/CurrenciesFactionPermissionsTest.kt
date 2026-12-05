package com.dansplugins.currencies.permission

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.permission.permissions.ChangeCurrencyDescription
import com.dansplugins.currencies.permission.permissions.ChangeCurrencyName
import com.dansplugins.currencies.permission.permissions.MintCurrency
import com.dansplugins.currencies.permission.permissions.RetireCurrency
import com.dansplugins.factionsystem.faction.permission.MfFactionPermission
import com.dansplugins.factionsystem.faction.permission.MfFactionPermissionType
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import com.dansplugins.factionsystem.faction.MfFaction
import com.dansplugins.factionsystem.faction.role.MfFactionRole
import com.dansplugins.factionsystem.faction.role.MfFactionRoles
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class CurrenciesFactionPermissionsTest {

    private val plugin = mockk<Currencies>(relaxed = true)
    private val medievalFactionsPermissions = plugin.medievalFactions.factionPermissions

    private val createCurrencyType = mockk<MfFactionPermissionType>()
    private val registered = mutableListOf<MfFactionPermissionType>()

    init {
        every { medievalFactionsPermissions.wrapSimplePermission("CREATE_CURRENCY", "Create currency", false) } returns createCurrencyType
        every { medievalFactionsPermissions.addPermissionType(any()) } answers { registered += firstArg<MfFactionPermissionType>() }
        // As in Medieval Factions, CREATE_CURRENCY parses only once a type for it has been registered.
        every { medievalFactionsPermissions.parse(any()) } answers {
            val name = firstArg<String>()
            if (name == "CREATE_CURRENCY" && registered.none { it === createCurrencyType }) null
            else MfFactionPermission(name, "Parsed", false)
        }
    }

    private val permissions = CurrenciesFactionPermissions(plugin)

    @Test
    fun `registers the create permission and every per-currency permission type with Medieval Factions`() {
        assertEquals(5, registered.size)
        assertSame(createCurrencyType, registered[0])
        assertEquals(
            listOf(RetireCurrency::class, ChangeCurrencyName::class, ChangeCurrencyDescription::class, MintCurrency::class),
            registered.drop(1).map { it::class }
        )
    }

    /** Medieval Factions cannot unregister a type, so the one from before a reload of Currencies alone is still there. */
    @Test
    fun `does not register the create permission again when Medieval Factions already parses it`() {
        val before = registered.size

        CurrenciesFactionPermissions(plugin)

        assertEquals(
            listOf(RetireCurrency::class, ChangeCurrencyName::class, ChangeCurrencyDescription::class, MintCurrency::class),
            registered.drop(before).map { it::class }
        )
        verify(exactly = 1) { medievalFactionsPermissions.wrapSimplePermission("CREATE_CURRENCY", "Create currency", false) }
    }

    @Test
    fun `create currency is parsed from its simple name`() {
        assertEquals("CREATE_CURRENCY", permissions.createCurrency.name)
    }

    @Test
    fun `per-currency permissions are parsed from names embedding the currency id`() {
        val id = CurrencyId("gold")
        permissions.retireCurrency(id)
        permissions.changeCurrencyName(id)
        permissions.changeCurrencyDescription(id)
        permissions.mintCurrency(id)

        verify {
            medievalFactionsPermissions.parse("RETIRE_CURRENCY(gold)")
            medievalFactionsPermissions.parse("CHANGE_CURRENCY_NAME(gold)")
            medievalFactionsPermissions.parse("CHANGE_CURRENCY_DESCRIPTION(gold)")
            medievalFactionsPermissions.parse("MINT_CURRENCY(gold)")
        }
        assertEquals("MINT_CURRENCY(gold)", permissions.mintCurrency(id).name)
    }

    /** The NullPointerException behind the player report: a currency not yet saved parses to null. */
    @Test
    fun `per-currency permissions of a currency that cannot be parsed fall back to a permission of the same name`() {
        every { medievalFactionsPermissions.parse(any()) } returns null
        val id = CurrencyId("doubloon")

        assertEquals("RETIRE_CURRENCY(doubloon)", permissions.retireCurrency(id).name)
        assertEquals("CHANGE_CURRENCY_NAME(doubloon)", permissions.changeCurrencyName(id).name)
        assertEquals("CHANGE_CURRENCY_DESCRIPTION(doubloon)", permissions.changeCurrencyDescription(id).name)
        assertEquals("MINT_CURRENCY(doubloon)", permissions.mintCurrency(id).name)
        assertFalse(permissions.mintCurrency(id).default)
        // Permissions compare by name, so the fallback is checked exactly as the parsed one would be.
        assertEquals(MfFactionPermission("MINT_CURRENCY(doubloon)", "Parsed", false), permissions.mintCurrency(id))
    }

    @Test
    fun `permission names are built from the currency id alone`() {
        assertEquals(
            listOf(
                "RETIRE_CURRENCY(gold)", "CHANGE_CURRENCY_NAME(gold)", "CHANGE_CURRENCY_DESCRIPTION(gold)", "MINT_CURRENCY(gold)",
                "SET_ROLE_PERMISSION(RETIRE_CURRENCY(gold))", "SET_ROLE_PERMISSION(CHANGE_CURRENCY_NAME(gold))",
                "SET_ROLE_PERMISSION(CHANGE_CURRENCY_DESCRIPTION(gold))", "SET_ROLE_PERMISSION(MINT_CURRENCY(gold))"
            ),
            CurrenciesFactionPermissions.currencyPermissionNames(CurrencyId("gold"))
        )
    }

    private val gold = CurrencyId("gold")
    private val goldNames = CurrenciesFactionPermissions.currencyPermissionNames(gold)

    private fun role(name: String, permissionsByName: Map<String, Boolean?>) =
        MfFactionRole(plugin = plugin.medievalFactions, name = name, permissionsByName = permissionsByName)

    private fun faction(vararg roles: MfFactionRole, defaults: Map<String, Boolean> = emptyMap()) = MfFaction(
        plugin = plugin.medievalFactions,
        name = "Faction",
        defaultPermissionsByName = defaults,
        roles = MfFactionRoles(defaultRoleId = roles.first().id, roles = roles.toList())
    )

    @Test
    fun `a currency's permissions are denied by default and granted to roles that may create currencies`() {
        val owner = role("Owner", mapOf("CREATE_CURRENCY" to true))
        val member = role("Member", emptyMap())
        val updated = permissions.withCurrencyPermissions(faction(owner, member, defaults = mapOf("CHANGE_NAME" to false)), gold)!!

        assertEquals(mapOf("CHANGE_NAME" to false) + goldNames.associateWith { false }, updated.defaultPermissionsByName)
        assertEquals(mapOf("CREATE_CURRENCY" to true) + goldNames.associateWith { true }, updated.roles[0].permissionsByName)
        assertEquals(emptyMap<String, Boolean?>(), updated.roles[1].permissionsByName)
        assertEquals(listOf(owner.id, member.id), updated.roles.map { it.id })
        assertEquals("Faction", updated.name)
    }

    @Test
    fun `permissions a faction already holds are never changed`() {
        val mint = "MINT_CURRENCY(gold)"
        val owner = role("Owner", mapOf("CREATE_CURRENCY" to true, mint to false))
        val updated = permissions.withCurrencyPermissions(faction(owner, defaults = mapOf(mint to true)), gold)!!

        assertEquals(true, updated.defaultPermissionsByName[mint])
        assertEquals(false, updated.roles.single().permissionsByName[mint])
    }

    @Test
    fun `a faction already holding every permission is left as it is`() {
        val owner = role("Owner", mapOf("CREATE_CURRENCY" to true) + goldNames.associateWith { true })
        assertNull(permissions.withCurrencyPermissions(faction(owner, defaults = goldNames.associateWith { false }), gold))
    }

    @Test
    fun `a faction lacks a currency's permissions only when it holds none of them`() {
        val owner = role("Owner", mapOf("CREATE_CURRENCY" to true))
        assertTrue(permissions.lacksCurrencyPermissions(faction(owner), gold))
        assertFalse(permissions.lacksCurrencyPermissions(faction(owner, defaults = mapOf("MINT_CURRENCY(gold)" to false)), gold))
        assertFalse(permissions.lacksCurrencyPermissions(faction(role("Owner", mapOf("RETIRE_CURRENCY(gold)" to false))), gold))
        assertTrue(permissions.lacksCurrencyPermissions(faction(owner, defaults = mapOf("MINT_CURRENCY(silver)" to false)), gold))
    }
}
