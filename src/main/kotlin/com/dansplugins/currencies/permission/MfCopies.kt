package com.dansplugins.currencies.permission

import com.dansplugins.factionsystem.faction.MfFaction
import com.dansplugins.factionsystem.faction.role.MfFactionRole
import com.dansplugins.factionsystem.faction.role.MfFactionRoles
import com.dansplugins.factionsystem.player.MfPlayer
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Copies Medieval Factions' data classes without linking against their generated `copy` methods.
 *
 * Currencies is compiled against Medieval Factions 5.5.0, and a Kotlin data class's `copy` changes
 * its JVM signature whenever a property is added. Linked against the release jars
 * (`scripts/check_mf_linkage.py`), `MfFaction` gained one in 8.0.0, and `MfFactionRole` and
 * `MfPlayer` one each in 11.0.0, so a direct call to
 * `copy(...)` compiled here fails with `NoSuchMethodError` on those versions. These helpers find
 * the running version's `copy` and `componentN` methods by reflection, pass every property through
 * unchanged, and replace only the ones asked for, matched by parameter type (or position, where a
 * type is not unique).
 */
object MfCopies {

    fun faction(faction: MfFaction, defaultPermissionsByName: Map<String, Boolean>, roles: MfFactionRoles): MfFaction =
        copyReplacing(faction) { types, args ->
            args[indexOfOnly(types, Map::class.java, faction)] = defaultPermissionsByName
            args[indexOfOnly(types, MfFactionRoles::class.java, faction)] = roles
        }

    fun role(role: MfFactionRole, permissionsByName: Map<String, Boolean?>): MfFactionRole =
        copyReplacing(role) { types, args ->
            args[indexOfOnly(types, Map::class.java, role)] = permissionsByName
        }

    /**
     * `power` is the fourth property of `MfPlayer` in every version from 5.5.0 to 11.2.0. Its type
     * is not unique, so the position is checked against [MfPlayer.power] before it is replaced.
     */
    fun player(player: MfPlayer, power: Double): MfPlayer =
        copyReplacing(player) { types, args ->
            val index = PLAYER_POWER_INDEX
            check(types.size > index && types[index] == java.lang.Double.TYPE && args[index] == player.power) {
                "Unsupported Medieval Factions version: MfPlayer's power is not its property ${index + 1}"
            }
            args[index] = power
        }

    private const val PLAYER_POWER_INDEX = 3

    private fun indexOfOnly(types: Array<Class<*>>, type: Class<*>, source: Any): Int {
        val indices = types.indices.filter { types[it] == type }
        check(indices.size == 1) {
            "Unsupported Medieval Factions version: ${source.javaClass.simpleName}.copy has ${indices.size} parameters of type ${type.simpleName}"
        }
        return indices.single()
    }

    /**
     * Calls [source]'s data class `copy` with each argument taken from the matching `componentN`,
     * after [replace] has changed the ones it needs to.
     */
    internal fun <T : Any> copyReplacing(source: T, replace: (types: Array<Class<*>>, args: Array<Any?>) -> Unit): T {
        // The data class itself, which a proxy or subclass of it would not be.
        val (type, copy) = generateSequence<Class<*>>(source.javaClass) { it.superclass }
            .firstNotNullOfOrNull { candidate -> candidate.declaredMethods.singleOrNull { it.isCopy(candidate) }?.let { candidate to it } }
            ?: throw IllegalStateException("Unsupported Medieval Factions version: ${source.javaClass.simpleName} has no single copy method")
        val types = copy.parameterTypes
        val args = arrayOfNulls<Any?>(types.size)
        for (index in types.indices) {
            val component = type.component(index + 1)
            args[index] = component.invokeUnwrapped(source)
        }
        replace(types, args)
        @Suppress("UNCHECKED_CAST")
        return copy.invokeUnwrapped(source, *args) as T
    }

    private fun Method.isCopy(type: Class<*>) =
        (name == "copy" || name.startsWith("copy-"))
            && !Modifier.isStatic(modifiers)
            && returnType == type

    private fun Class<*>.component(n: Int): Method =
        declaredMethods.singleOrNull {
            (it.name == "component$n" || it.name.startsWith("component$n-")) && it.parameterCount == 0 && !Modifier.isStatic(it.modifiers)
        } ?: throw IllegalStateException("Unsupported Medieval Factions version: $simpleName has no single component$n")

    private fun Method.invokeUnwrapped(target: Any, vararg args: Any?): Any? {
        isAccessible = true
        return try {
            invoke(target, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }
}
