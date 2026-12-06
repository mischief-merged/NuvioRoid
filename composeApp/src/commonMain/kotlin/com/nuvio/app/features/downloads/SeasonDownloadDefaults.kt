package com.nuvio.app.features.downloads

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nuvio.app.features.debrid.DebridStreamLanguage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What the user last chose for a season download. A null bitrate or language means no preference. */
@Serializable
internal data class SeasonDownloadDefaults(
    val quality: BatchQuality = BatchQuality.BestAvailable,
    val maxBitrateMbps: Int? = null,
    val audioLanguage: DebridStreamLanguage? = null,
    val sizePreference: DownloadSizePreference? = null,
) {
    fun normalized(): SeasonDownloadDefaults = copy(
        maxBitrateMbps = maxBitrateMbps?.takeIf { it in maxBitrateOptions },
        audioLanguage = audioLanguage?.takeIf { it in audioLanguageOptions },
    )

    companion object {
        val maxBitrateOptions: List<Int?> = listOf(null, 4, 8, 10, 15, 25, 40)

        // Only languages a source can be tagged with are offered. MULTI and UNKNOWN describe a
        // source, not a preference.
        val audioLanguageOptions: List<DebridStreamLanguage?> = listOf<DebridStreamLanguage?>(null) +
            DebridStreamLanguage.entries.filter { it != DebridStreamLanguage.MULTI && it != DebridStreamLanguage.UNKNOWN }
    }
}

internal object SeasonDownloadDefaultsRepository {
    private val json = Json { ignoreUnknownKeys = true }

    fun load(profileId: Int): SeasonDownloadDefaults {
        val payload = SeasonDownloadDefaultsStorage.loadPayload(profileId)?.takeIf { it.isNotBlank() }
            ?: return SeasonDownloadDefaults()
        return runCatching { json.decodeFromString<SeasonDownloadDefaults>(payload).normalized() }
            .getOrDefault(SeasonDownloadDefaults())
    }

    /** True when [profileId] has saved choices of its own, however it saved them. */
    fun hasSaved(profileId: Int): Boolean =
        !SeasonDownloadDefaultsStorage.loadPayload(profileId).isNullOrBlank()

    /** Playback preferences are independent of download profiles after the legacy snapshot. */
    fun savePlaybackChoices(profileId: Int, defaults: SeasonDownloadDefaults) {
        DownloadProfilesRepository.savePlaybackChoices(profileId, defaults)
    }

    /** Only for a caller explicitly changing legacy download choices. */
    fun save(profileId: Int, defaults: SeasonDownloadDefaults) {
        DownloadProfilesRepository.saveLegacyChoices(profileId, defaults)
    }
}

/** A dialog snapshot stays tied to the app profile that opened it. */
internal class SeasonDownloadChoices(
    val profileId: Int,
    saved: SeasonDownloadDefaults? = null,
    val kind: DownloadKind? = null,
    val settings: DownloadProfileSettings = DownloadProfilesRepository.load(profileId),
) {
    private val playbackEditor = saved != null
    private val initial = saved ?: settings.defaultProfile(kind).choices
    val profiles get() = settings.profiles
    var selectedId by mutableStateOf(settings.defaultProfile(kind).id)
        private set
    private var qualitySelected = false
    private var selectedQuality by mutableStateOf(initial.quality)
    var quality: BatchQuality
        get() = selectedQuality
        set(value) {
            selectedQuality = value
            // Picking Best available explicitly also overrides a profile with that quality value.
            qualitySelected = true
        }
    var maxBitrateMbps by mutableStateOf(initial.maxBitrateMbps)
    var audioLanguage by mutableStateOf(initial.audioLanguage)
    var justThisTime by mutableStateOf(false)
    var dontAskAgain by mutableStateOf(false)
    var advanced by mutableStateOf(false)

    fun selectProfile(id: String) {
        val profile = profiles.firstOrNull { it.id == id } ?: return
        selectedId = id
        quality = profile.choices.quality
        qualitySelected = false
        maxBitrateMbps = profile.choices.maxBitrateMbps
        audioLanguage = profile.choices.audioLanguage
        advanced = false
    }

    fun confirm(): SeasonDownloadDefaults {
        val selected = profiles.first { it.id == selectedId }.choices
        val edited = quality != selected.quality || maxBitrateMbps != selected.maxBitrateMbps || audioLanguage != selected.audioLanguage
        if (advanced) {
            val preference = if (!qualitySelected && maxBitrateMbps == selected.maxBitrateMbps && selected.sizePreference != null) {
                selected.sizePreference
            } else when {
                quality == BatchQuality.BestAvailable -> DownloadSizePreference(largestFirst = true, preferNormalEncode = false)
                maxBitrateMbps == null -> DownloadSizePreference()
                else -> null
            }
            return SeasonDownloadDefaults(quality, maxBitrateMbps, audioLanguage, preference).normalized()
        }
        if (edited || playbackEditor) {
            val choices = SeasonDownloadDefaults(quality, maxBitrateMbps, audioLanguage).normalized()
            if (!justThisTime) {
                if (playbackEditor) SeasonDownloadDefaultsRepository.savePlaybackChoices(profileId, choices)
                else DownloadProfilesRepository.saveLegacyChoices(profileId, choices)
            }
            return choices
        }
        if (!justThisTime) DownloadProfilesRepository.confirm(profileId, selectedId, dontAskAgain, kind)
        return selected
    }
}
