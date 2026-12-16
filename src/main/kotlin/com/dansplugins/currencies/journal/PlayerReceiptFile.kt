package com.dansplugins.currencies.journal

import com.dansplugins.currencies.Currencies
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.persistence.PersistentDataType
import java.io.File

/**
 * A player's receipts, kept in the persistent data container Bukkit writes in the same file as the
 * inventory. Changing the container and the inventory in one main-thread step therefore puts both
 * in every later save of the player's data, or neither.
 */
class PlayerReceiptFile(
    private val plugin: Currencies,
    private val player: Player,
    private val locate: (Player) -> File? = { PlayerDataFile.find(plugin, it) }
) : ReceiptFile {

    override val owner: String get() = player.uniqueId.toString()


    private val key = NamespacedKey(plugin, KEY)

    override fun read(): Receipts =
        Receipts.decode(player.persistentDataContainer.get(key, PersistentDataType.STRING))

    override fun write(receipts: Receipts) {
        if (receipts.isEmpty) player.persistentDataContainer.remove(key)
        else player.persistentDataContainer.set(key, PersistentDataType.STRING, receipts.encode())
    }

    /**
     * Writes the player's data now. Not for a player who has left (their data was saved on quit,
     * after the receipt was added) or who left and rejoined (this object's inventory is stale).
     *
     * Paper's `saveData` logs a failed write (a full disk, a locked file) and returns normally, so
     * success is checked from the file itself: if the player's data file is there and was not
     * replaced by this call, and was not written in the few seconds before it either, the save did
     * not happen. That throws [PlayerDataSaveException], so that the caller does not tell the
     * database about a change the disk does not have: both stores then agree after a crash, on the
     * older state. A file that cannot be found, or was written moments ago, counts as saved.
     */
    override fun saveData() {
        if (!player.isOnline || plugin.server.getPlayer(player.uniqueId) !== player) return
        val file = locate(player)
        val before = file?.let { PlayerDataFile.stamp(it) }
        val startedAt = System.currentTimeMillis()
        try {
            player.saveData()
        } catch (e: Exception) {
            throw PlayerDataSaveException("Failed to save the player data of ${player.name}: ${e.message}", e)
        }
        if (file != null && before != null && PlayerDataFile.unchanged(before, PlayerDataFile.stamp(file), startedAt)) {
            throw PlayerDataSaveException("The player data file of ${player.name} was not written by the save")
        }
    }

    private companion object {
        const val KEY = "coin_receipts"
    }
}

/** Where Paper keeps a player's data file, and how to tell whether a save replaced it. */
object PlayerDataFile {
    /** What a file looked like at one moment: when it was modified, how large it was, and which file it was (inode). */
    data class Stamp(val modified: Long, val size: Long, val key: Any?)

    fun find(plugin: Currencies, player: Player): File? {
        val name = "${player.uniqueId}.dat"
        for (world in plugin.server.worlds) for (dir in listOf("playerdata", "players/data")) {
            val file = File(world.worldFolder, "$dir/$name")
            if (file.isFile) return file
        }
        return null
    }

    fun stamp(file: File): Stamp? = try {
        val attrs = java.nio.file.Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
        Stamp(attrs.lastModifiedTime().toMillis(), attrs.size(), attrs.fileKey())
    } catch (e: java.io.IOException) {
        null
    }

    /** True when [after] shows no save: same file, same time, same size, and last written well before [startedAt]. */
    fun unchanged(before: Stamp, after: Stamp?, startedAt: Long): Boolean =
        after != null && before == after && before.modified < startedAt - RECENT_MILLIS

    /** A file written this recently may legitimately look the same after a second save on a coarse clock. */
    const val RECENT_MILLIS = 3_000L
}
