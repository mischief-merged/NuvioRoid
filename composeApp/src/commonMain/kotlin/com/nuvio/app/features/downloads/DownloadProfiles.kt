package com.nuvio.app.features.downloads

import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal enum class DownloadKind { Films, Shows, Automatic }

internal data class DownloadSizeRange(val minBytes: Long, val maxBytes: Long)

/** Decimal bytes, scaled from a two-hour film or a 45-minute episode. */
@Serializable
internal data class DownloadSizePreference(
    val filmMinBytes: Long? = null,
    val filmMaxBytes: Long? = null,
    val episodeMinBytes: Long? = null,
    val episodeMaxBytes: Long? = null,
    val preferEfficient: Boolean = false,
    val largestFirst: Boolean = false,
    val preferNormalEncode: Boolean = true,
    val resolutions: List<Int> = emptyList(),
) {
    fun range(runtimeMinutes: Int?, movie: Boolean): DownloadSizeRange? {
        val min = (if (movie) filmMinBytes else episodeMinBytes) ?: return null
        val max = (if (movie) filmMaxBytes else episodeMaxBytes) ?: return null
        if (min < 0 || max < min || max > 1_000_000_000_000L) return null
        val reference = if (movie) 120 else 45
        val minutes = runtimeMinutes?.takeIf { it > 0 }?.coerceAtMost(10_000) ?: reference
        return DownloadSizeRange(min * minutes / reference, max * minutes / reference)
    }

    fun isAbove(bytes: Long, runtimeMinutes: Int?, movie: Boolean): Boolean =
        range(runtimeMinutes, movie)?.let { bytes > it.maxBytes } == true
}

@Serializable
internal data class DownloadProfile(
    val id: String,
    // Built-in labels come from resources; only user-entered names are stored here.
    val name: String = "",
    val choices: SeasonDownloadDefaults,
) {
    val builtIn: Boolean get() = id in builtIns.map { it.id }

    companion object {
        val laptop = DownloadProfile("laptop", choices = SeasonDownloadDefaults(
            sizePreference = DownloadSizePreference(1_000_000_000, 2_000_000_000, 300_000_000, 700_000_000, preferEfficient = true, resolutions = listOf(720, 1080)),
        ))
        val tv = DownloadProfile("tv", choices = SeasonDownloadDefaults(
            sizePreference = DownloadSizePreference(8_000_000_000, 15_000_000_000, 3_000_000_000, 5_625_000_000, resolutions = listOf(1080, 2160)),
        ))
        val best = DownloadProfile("best", choices = SeasonDownloadDefaults(
            sizePreference = DownloadSizePreference(largestFirst = true, preferNormalEncode = false),
        ))
        val builtIns: List<DownloadProfile> get() = listOf(laptop, tv, best)
    }
}

@Serializable
internal data class DownloadProfileSettings(
    val profiles: List<DownloadProfile> = DownloadProfile.builtIns,
    val defaultId: String = "laptop",
    val askEachTime: Boolean = true,
    val filmDefaultId: String? = null,
    val showDefaultId: String? = null,
    val automaticDefaultId: String? = null,
) {
    fun defaultProfile(kind: DownloadKind? = null): DownloadProfile {
        val id = when (kind) {
            DownloadKind.Films -> filmDefaultId
            DownloadKind.Shows -> showDefaultId
            DownloadKind.Automatic -> automaticDefaultId
            null -> null
        } ?: defaultId
        return profiles.firstOrNull { it.id == id }
            ?: profiles.firstOrNull { it.id == defaultId } ?: DownloadProfile.laptop
    }
}

/** Legacy data is read without rewriting it. All profile writes use a separate storage key. */
internal object DownloadProfilesRepository {
    // UI reads and writes run here so disk work stays off the interface thread and writes are ordered.
    val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(profileId: Int): DownloadProfileSettings {
        val payload = SeasonDownloadDefaultsStorage.loadProfilesPayload(profileId)
        val saved = payload?.takeIf { it.isNotBlank() }?.let {
            runCatching { json.decodeFromString<DownloadProfileSettings>(it) }.getOrNull()
        }
        if (saved != null) {
            val profiles = saved.profiles.filter { it.id.isNotBlank() }.distinctBy { it.id }
                .map { it.copy(name = it.name.trim().take(80), choices = it.choices.normalized()) }
            val complete = profiles + DownloadProfile.builtIns.filter { built -> profiles.none { it.id == built.id } }
            return saved.copy(profiles = complete, defaultId = saved.defaultId.takeIf { id -> complete.any { it.id == id } } ?: "laptop")
        }
        if (SeasonDownloadDefaultsRepository.hasSaved(profileId)) {
            return DownloadProfileSettings(
                profiles = DownloadProfile.builtIns + DownloadProfile("custom", choices = SeasonDownloadDefaultsRepository.load(profileId)),
                defaultId = "custom",
            )
        }
        return DownloadProfileSettings()
    }

    fun choices(profileId: Int, kind: DownloadKind? = null): SeasonDownloadDefaults = load(profileId).defaultProfile(kind).choices

    private fun save(profileId: Int, settings: DownloadProfileSettings) {
        SeasonDownloadDefaultsStorage.saveProfilesPayload(profileId, json.encodeToString(settings))
    }

    fun setAsk(profileId: Int, ask: Boolean) = save(profileId, load(profileId).copy(askEachTime = ask))

    fun setDefault(profileId: Int, id: String?, kind: DownloadKind? = null) {
        val current = load(profileId)
        require(id == null || current.profiles.any { it.id == id })
        save(profileId, when (kind) {
            DownloadKind.Films -> current.copy(filmDefaultId = id)
            DownloadKind.Shows -> current.copy(showDefaultId = id)
            DownloadKind.Automatic -> current.copy(automaticDefaultId = id)
            null -> current.copy(defaultId = id ?: "laptop")
        })
    }

    fun confirm(profileId: Int, id: String, dontAskAgain: Boolean, kind: DownloadKind?) {
        val current = load(profileId)
        require(current.profiles.any { it.id == id })
        // Separate defaults take effect only after the user sets one in Settings.
        val updated = when {
            kind == DownloadKind.Films && current.filmDefaultId != null -> current.copy(filmDefaultId = id)
            kind == DownloadKind.Shows && current.showDefaultId != null -> current.copy(showDefaultId = id)
            kind == DownloadKind.Automatic && current.automaticDefaultId != null -> current.copy(automaticDefaultId = id)
            else -> current.copy(defaultId = id)
        }
        save(profileId, updated.copy(askEachTime = if (dontAskAgain) false else current.askEachTime))
    }

    fun create(profileId: Int, name: String, choices: SeasonDownloadDefaults): DownloadProfile {
        val current = load(profileId)
        val id = generateSequence { "user-${Random.nextLong().toULong().toString(16)}" }
            .first { candidate -> current.profiles.none { it.id == candidate } }
        val profile = DownloadProfile(id, name.trim().take(80), choices.normalized())
        require(profile.name.isNotBlank())
        save(profileId, current.copy(profiles = current.profiles + profile))
        return profile
    }

    fun edit(profileId: Int, profile: DownloadProfile) {
        val current = load(profileId)
        require(current.profiles.any { it.id == profile.id })
        require(profile.builtIn || profile.id == "custom" || profile.name.isNotBlank())
        save(profileId, current.copy(profiles = current.profiles.map {
            if (it.id == profile.id) profile.copy(name = profile.name.trim().take(80), choices = profile.choices.normalized()) else it
        }))
    }

    fun duplicate(profileId: Int, id: String, name: String): DownloadProfile =
        create(profileId, name, load(profileId).profiles.first { it.id == id }.choices)

    fun delete(profileId: Int, id: String) {
        if (DownloadProfile.builtIns.any { it.id == id }) return
        val current = load(profileId)
        save(profileId, current.copy(
            profiles = current.profiles.filterNot { it.id == id },
            defaultId = current.defaultId.takeUnless { it == id } ?: "laptop",
            filmDefaultId = current.filmDefaultId.takeUnless { it == id },
            showDefaultId = current.showDefaultId.takeUnless { it == id },
            automaticDefaultId = current.automaticDefaultId.takeUnless { it == id },
        ))
    }

    fun savePlaybackChoices(profileId: Int, choices: SeasonDownloadDefaults) {
        // Capture older download choices before replacing the legacy playback payload.
        val current = load(profileId)
        SeasonDownloadDefaultsStorage.saveChoicesAndProfiles(profileId,
            json.encodeToString(choices.normalized()), json.encodeToString(current))
    }

    fun saveLegacyChoices(profileId: Int, choices: SeasonDownloadDefaults) {
        val current = load(profileId)
        val custom = DownloadProfile("custom", choices = choices.normalized())
        val updated = current.copy(
            profiles = current.profiles.filterNot { it.id == "custom" } + custom,
            defaultId = "custom",
        )
        SeasonDownloadDefaultsStorage.saveChoicesAndProfiles(profileId,
            json.encodeToString(choices.normalized()), json.encodeToString(updated))
    }

    fun reset(profileId: Int, id: String) {
        DownloadProfile.builtIns.firstOrNull { it.id == id }?.let { edit(profileId, it) }
    }
}
