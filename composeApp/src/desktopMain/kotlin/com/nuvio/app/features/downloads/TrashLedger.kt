package com.nuvio.app.features.downloads

import com.nuvio.app.core.storage.DesktopStorage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** How long a download the app moved to the Trash stays there before the app empties it. */
internal enum class TrashRetention(val days: Int) {
    Off(0), Week(7), Month(30), Quarter(90);

    companion object {
        fun ofDays(days: Int?): TrashRetention = entries.firstOrNull { it.days == days } ?: Off
    }
}

@Serializable
internal data class TrashedByApp(val path: String, val key: String?, val atEpochMs: Long)

/**
 * The files and folders the app itself moved to the Trash, so that the app can later empty only
 * those. Nothing is permanently deleted while the setting is Off, and an item is deleted only when
 * it is still inside a Trash folder and is still the same file the app put there.
 */
internal class TrashLedgerCore(
    private val load: () -> String?,
    private val save: (String) -> Unit,
    private val loadRetention: () -> Int?,
    private val saveRetention: (Int) -> Unit,
    private val identityOf: (Path) -> String? = DownloadMover::identityOf,
) {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }
    private val _retention = MutableStateFlow(TrashRetention.ofDays(loadRetention()))
    val retention: StateFlow<TrashRetention> = _retention.asStateFlow()

    fun setRetention(value: TrashRetention) = synchronized(lock) {
        saveRetention(value.days)
        _retention.value = value
    }

    fun entries(): List<TrashedByApp> = synchronized(lock) { read() }

    /** Notes that the app moved something to [inTrash]. */
    fun record(inTrash: Path, nowEpochMs: Long) = synchronized(lock) {
        val path = inTrash.toAbsolutePath().normalize().toString()
        val entry = TrashedByApp(path, identityOf(inTrash), nowEpochMs)
        write((read().filterNot { it.path == path } + entry).takeLast(MaxEntries))
    }

    /**
     * Permanently deletes what the app trashed longer ago than the setting allows. Returns the
     * paths that were deleted. An item that is gone, moved or replaced is forgotten, never deleted.
     */
    fun emptyOld(nowEpochMs: Long): Set<String> = synchronized(lock) {
        val days = _retention.value.days
        if (days <= 0) return emptySet()
        val cutoff = nowEpochMs - days * DayMs
        val kept = mutableListOf<TrashedByApp>()
        val deleted = mutableSetOf<String>()
        for (entry in read()) {
            val path = Paths.get(entry.path)
            when {
                !Files.exists(path, LinkOption.NOFOLLOW_LINKS) -> Unit
                entry.atEpochMs > cutoff -> kept += entry
                deleteIfStillOurs(path, entry.key) -> deleted += entry.path
                else -> Unit
            }
        }
        write(kept)
        deleted
    }

    /** Deletes [path] only when it is inside a Trash folder and still matches [key]. */
    fun deleteIfStillOurs(path: Path, key: String?): Boolean {
        if (key == null || !isInsideTrash(path) || Files.isSymbolicLink(path)) return false
        if (!DownloadMover.sameIdentity(identityOf(path), key)) return false
        return runCatching { deleteTree(path); true }.getOrDefault(false)
    }

    private fun read(): List<TrashedByApp> =
        load()?.let { runCatching { json.decodeFromString<List<TrashedByApp>>(it) }.getOrNull() } ?: emptyList()

    private fun write(entries: List<TrashedByApp>) = save(json.encodeToString(entries))

    companion object {
        const val MaxEntries = 5_000
        private const val DayMs = 24L * 60 * 60 * 1000

        /** The user's Trash (`~/.Trash`) or a drive's (`/Volumes/x/.Trashes/<uid>`). */
        fun isInsideTrash(path: Path): Boolean {
            val names = path.toAbsolutePath().normalize().map { it.toString() }
            return names.dropLast(1).any { it == ".Trash" || it == ".Trashes" }
        }

        /** Deletes a file, or a folder and what is in it, without following links out of it. */
        fun deleteTree(path: Path) {
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(path)
                return
            }
            Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }
}

internal object TrashLedger {
    private val store get() = DesktopStorage.store("nuvio_trash_ledger")
    val core: TrashLedgerCore by lazy {
        TrashLedgerCore(
            load = { store.getString("entries") },
            save = { store.putString("entries", it) },
            loadRetention = { store.getInt("retention_days") },
            saveRetention = { store.putInt("retention_days", it) },
        )
    }
}
