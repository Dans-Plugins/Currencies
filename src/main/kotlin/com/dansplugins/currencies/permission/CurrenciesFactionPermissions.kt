package com.dansplugins.currencies.permission

import com.dansplugins.currencies.Currencies
import com.dansplugins.currencies.currency.CurrencyId
import com.dansplugins.currencies.permission.permissions.ChangeCurrencyDescription
import com.dansplugins.currencies.permission.permissions.ChangeCurrencyName
import com.dansplugins.currencies.permission.permissions.MintCurrency
import com.dansplugins.currencies.permission.permissions.RetireCurrency
import com.dansplugins.factionsystem.faction.MfFaction
import com.dansplugins.factionsystem.faction.permission.MfFactionPermission

class CurrenciesFactionPermissions(private val plugin: Currencies) {

    private val medievalFactions = plugin.medievalFactions

    init {
        val permissions = medievalFactions.factionPermissions
        // Medieval Factions cannot unregister a permission type, so after Currencies is reloaded on
        // its own the one registered last time is still there and still parses the name.
        if (permissions.parse(CREATE_CURRENCY) == null) {
            permissions.addPermissionType(permissions.wrapSimplePermission(CREATE_CURRENCY, "Create currency", false))
        }
        permissions.addPermissionType(RetireCurrency(plugin))
        permissions.addPermissionType(ChangeCurrencyName(plugin))
        permissions.addPermissionType(ChangeCurrencyDescription(plugin))
        permissions.addPermissionType(MintCurrency(plugin))
    }

    val createCurrency = medievalFactions.factionPermissions.parse(CREATE_CURRENCY)!!

    // Medieval Factions parses these names through the permission types above, which look the
    // currency up in the currency service. A currency that is not (yet) there parses to null, so
    // each falls back to a permission of the same name: permissions are compared by name, so the
    // fallback is checked exactly like the parsed one, and no caller ever receives null.
    fun retireCurrency(currencyId: CurrencyId) = parseOrNamed(retireCurrencyName(currencyId), "Retire currency - ${currencyId.value}")
    fun changeCurrencyName(currencyId: CurrencyId) = parseOrNamed(changeCurrencyNameName(currencyId), "Change currency name - ${currencyId.value}")
    fun changeCurrencyDescription(currencyId: CurrencyId) = parseOrNamed(changeCurrencyDescriptionName(currencyId), "Change currency description - ${currencyId.value}")
    fun mintCurrency(currencyId: CurrencyId) = parseOrNamed(mintCurrencyName(currencyId), "Mint currency - ${currencyId.value}")

    private fun parseOrNamed(name: String, translation: String): MfFactionPermission =
        medievalFactions.factionPermissions.parse(name) ?: MfFactionPermission(name, translation, false)

    /**
     * [faction] with the per-currency permissions of [currencyId] set up as `/currency create` sets
     * them: denied by default, and granted (with the right to grant them) to every role that may
     * create currencies. Only names the faction does not already hold are added, so nothing a
     * faction has already chosen is changed. Returns null when there is nothing to add.
     *
     * Names are built from the ID alone. Medieval Factions' `parse` and `setRolePermission` would
     * look the currency up, and it is not saved until this faction has been (#254), which is the
     * `NullPointerException` that broke `/currency create` from 3.5.0 on.
     */
    fun withCurrencyPermissions(faction: MfFaction, currencyId: CurrencyId): MfFaction? {
        val names = currencyPermissionNames(currencyId)
        val newDefaults = names.filterNot { faction.defaultPermissionsByName.containsKey(it) }.associateWith { false }
        var rolesChanged = false
        val roles = faction.roles.map { role ->
            if (!role.hasPermission(faction, createCurrency)) return@map role
            val grants = names.filterNot { role.permissionsByName.containsKey(it) }.associateWith { true }
            if (grants.isEmpty()) return@map role
            rolesChanged = true
            MfCopies.role(role, role.permissionsByName + grants)
        }
        if (newDefaults.isEmpty() && !rolesChanged) return null
        return MfCopies.faction(
            faction,
            defaultPermissionsByName = faction.defaultPermissionsByName + newDefaults,
            roles = faction.roles.copy(roles = roles)
        )
    }

    /**
     * Whether [faction] holds none of [currencyId]'s permission names, in its defaults or in any
     * role: the state a currency is left in when its permissions were never set up.
     */
    fun lacksCurrencyPermissions(faction: MfFaction, currencyId: CurrencyId): Boolean {
        val names = currencyPermissionNames(currencyId)
        return names.none { faction.defaultPermissionsByName.containsKey(it) }
            && faction.roles.none { role -> names.any { role.permissionsByName.containsKey(it) } }
    }

    companion object {
        const val CREATE_CURRENCY = "CREATE_CURRENCY"

        fun retireCurrencyName(currencyId: CurrencyId) = "RETIRE_CURRENCY(${currencyId.value})"
        fun changeCurrencyNameName(currencyId: CurrencyId) = "CHANGE_CURRENCY_NAME(${currencyId.value})"
        fun changeCurrencyDescriptionName(currencyId: CurrencyId) = "CHANGE_CURRENCY_DESCRIPTION(${currencyId.value})"
        fun mintCurrencyName(currencyId: CurrencyId) = "MINT_CURRENCY(${currencyId.value})"

        /** The name Medieval Factions gives the right to grant [permissionName] to a role, in every version from 5.5.0 to 11.2.0. */
        fun setRolePermissionName(permissionName: String) = "SET_ROLE_PERMISSION($permissionName)"

        /** The four per-currency permissions and the right to grant each, as `/currency create` sets them up. */
        fun currencyPermissionNames(currencyId: CurrencyId): List<String> {
            val permissions = listOf(
                retireCurrencyName(currencyId),
                changeCurrencyNameName(currencyId),
                changeCurrencyDescriptionName(currencyId),
                mintCurrencyName(currencyId)
            )
            return permissions + permissions.map(::setRolePermissionName)
        }
    }
}
