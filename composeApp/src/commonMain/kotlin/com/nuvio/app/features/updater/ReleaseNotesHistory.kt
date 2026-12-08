package com.nuvio.app.features.updater

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Bundled published notes plus the last fetched history, available without a connection. */
internal object LocalReleaseNotesHistory {
    private val heading = Regex("""(?m)^## \[([^]\n]+)](?:[^\n]*)$""")
    val entries: List<ReleaseNoteEntry> by lazy {
        val text = NuvioRoidUpdateConfig.BUNDLED_CHANGES
        val headings = heading.findAll(text).toList()
        headings.mapIndexedNotNull { index, match ->
            val version = NuvioRoidVersion.parse(match.groupValues[1]) ?: return@mapIndexedNotNull null
            val end = headings.getOrNull(index + 1)?.range?.first ?: text.length
            ReleaseNoteEntry(version, version.format(), "${NuvioRoidVersion.TAG_PREFIX}${version.format()}", version.format(), text.substring(match.range.last + 1, end).trim())
        }.sortedByDescending { it.version }
    }
    private val _history = MutableStateFlow<List<ReleaseNoteEntry>>(emptyList())
    val history = _history.asStateFlow()
    fun publish(cached: List<ReleaseNoteEntry>) { _history.value = merge(entries, cached) }

    fun merge(first: List<ReleaseNoteEntry>, second: List<ReleaseNoteEntry>): List<ReleaseNoteEntry> =
        (second + first).distinctBy { it.version.format() }.sortedByDescending { it.version }

    fun entriesForWhatsNew(currentVersion: NuvioRoidVersion, lastSeenVersion: NuvioRoidVersion?, allEntries: List<ReleaseNoteEntry> = entries): List<ReleaseNoteEntry> {
        if (lastSeenVersion != null && lastSeenVersion < currentVersion) {
            return ReleaseNotesParser.selectVersionRange(allEntries, lastSeenVersion, currentVersion)
        }
        return allEntries.filter { it.version.compareTo(currentVersion) == 0 }
    }
}

@Serializable
private data class SavedReleaseNote(val version: String, val tag: String, val title: String, val notes: String)

internal class ReleaseNotesArchive private constructor(
    private val read: suspend () -> String?,
    private val write: suspend (String) -> Unit,
    private val dispatcher: CoroutineDispatcher,
) {
    constructor() : this(AppUpdaterPlatform::readReleaseNotesHistory, AppUpdaterPlatform::writeReleaseNotesHistory, Dispatchers.Default)
    constructor(read: suspend () -> String?, write: suspend (String) -> Unit) : this(read, write, Dispatchers.Unconfined)
    private val json = Json { ignoreUnknownKeys = true }
    suspend fun load(): List<ReleaseNoteEntry> = withContext(dispatcher) { runCatching {
        json.decodeFromString<List<SavedReleaseNote>>(read() ?: "[]").mapNotNull { saved ->
            val version = NuvioRoidVersion.parse(saved.version) ?: return@mapNotNull null
            ReleaseNoteEntry(version, version.format(), saved.tag, saved.title, saved.notes)
        }
    }.getOrDefault(emptyList()) }

    suspend fun remember(entries: List<ReleaseNoteEntry>) = withContext(dispatcher) {
        val combined = LocalReleaseNotesHistory.merge(load(), entries)
        val text = json.encodeToString(combined.map { SavedReleaseNote(it.version.format(), it.tag, it.title, it.notes) })
        require(text.encodeToByteArray().size <= 8 * 1024 * 1024) { "release-history-full" }
        write(text)
        LocalReleaseNotesHistory.publish(combined)
    }
}
