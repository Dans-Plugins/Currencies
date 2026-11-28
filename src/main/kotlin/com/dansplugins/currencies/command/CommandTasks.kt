package com.dansplugins.currencies.command

import com.dansplugins.currencies.Currencies
import org.bukkit.ChatColor.RED
import org.bukkit.command.CommandSender
import java.util.logging.Level.SEVERE

/**
 * Runs a command's work on the scheduler's async thread, so database and faction lookups stay off
 * the main thread, without letting an exception escape the task.
 *
 * An exception thrown inside a scheduled task never reaches Bukkit's command handler, so it used to
 * leave only a stack trace in the console and silence in chat. Here it is caught, the sender is
 * told in red that [action] failed, and the cause is logged as SEVERE.
 *
 * Inventory, entity and world access must not happen in [task]; hand it back with
 * [runCommandTaskSync].
 */
fun Currencies.runCommandTaskAsync(sender: CommandSender, action: String, task: () -> Unit) {
    server.scheduler.runTaskAsynchronously(this, guarded(sender, action, task))
}

/** As [runCommandTaskAsync], but on the main thread, for work that touches inventories, entities or worlds. */
fun Currencies.runCommandTaskSync(sender: CommandSender, action: String, task: () -> Unit) {
    server.scheduler.runTask(this, guarded(sender, action, task))
}

/** The message a sender is shown when [action] fails with an unexpected error. */
fun commandFailureMessage(action: String) =
    "${RED}Something went wrong while $action. The error has been logged for the server staff."

private fun Currencies.guarded(sender: CommandSender, action: String, task: () -> Unit) = Runnable {
    try {
        task()
    } catch (e: Exception) {
        reportFailure(sender, action, "Failed while $action for ${sender.name}: ${e.message}", e)
    } catch (e: LinkageError) {
        // A Medieval Factions API this build was linked against is missing from the running
        // version. It used to escape the task like any other error, with nothing said to the player.
        val mfVersion = server.pluginManager.getPlugin(Currencies.MEDIEVAL_FACTIONS_PLUGIN_NAME)?.description?.version ?: "unknown"
        reportFailure(
            sender, action,
            "Failed while $action for ${sender.name}: Currencies ${description.version} is not compatible with " +
                "Medieval Factions $mfVersion here (${e.javaClass.simpleName}: ${e.message})",
            e
        )
    }
}

private fun Currencies.reportFailure(sender: CommandSender, action: String, message: String, e: Throwable) {
    logger.log(SEVERE, message, e)
    try {
        sender.sendMessage(commandFailureMessage(action))
    } catch (ignored: Exception) {
        // The sender may have left; the failure is already logged.
    }
}
