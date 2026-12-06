package com.nuvio.app.features.downloads

import com.nuvio.app.core.ui.NuvioToastController
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_size_notice_not_saved
import org.jetbrains.compose.resources.getString

/** The limit selected for this download, independent of later changes to its profile. */
@Serializable
internal data class DownloadSizeTarget(val maxBytes: Long) {
    fun isExceededBy(item: DownloadItem): Boolean {
        val size = if (item.status == DownloadStatus.Completed && item.downloadedBytes > 0L) item.downloadedBytes
            else item.totalBytes?.takeIf { it > 0L } ?: item.expectedSizeBytes?.takeIf { it > 0L }
                ?: item.sourceFileSizeBytes?.takeIf { it > 0L } ?: 0L
        return maxOf(size, item.downloadedBytes) > maxBytes
    }
}

internal class DownloadSizeTargetStore(
    private val loadPayload: (Int) -> String? = SeasonDownloadDefaultsStorage::loadSizeTargetsPayload,
    private val savePayload: (Int, String) -> Unit = SeasonDownloadDefaultsStorage::saveSizeTargetsPayload,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutableState = MutableStateFlow<Map<Int, Map<String, DownloadSizeTarget>>>(emptyMap())
    val state = mutableState.asStateFlow()

    private fun loadNow(profileId: Int): Map<String, DownloadSizeTarget> {
        val saved = loadPayload(profileId)?.takeIf { it.isNotBlank() }
            ?.let { json.decodeFromString<Map<String, DownloadSizeTarget>>(it) }
            .orEmpty().filterValues { it.maxBytes >= 0L }
        mutableState.update { it + (profileId to saved) }
        return saved
    }

    suspend fun load(profileId: Int): Map<String, DownloadSizeTarget> =
        withContext(DownloadProfilesRepository.dispatcher) {
            runCatching { loadNow(profileId) }.getOrElse { mutableState.value[profileId].orEmpty() }
        }

    /** A stop after enqueue still finishes this small settings write; transfer state is never changed. */
    suspend fun record(profileId: Int, downloadId: String, target: DownloadSizeTarget): Boolean =
        withContext(NonCancellable + DownloadProfilesRepository.dispatcher) {
            require(target.maxBytes >= 0L)
            val current = runCatching { loadNow(profileId) }.getOrElse { return@withContext false }
            val updated = current + (downloadId to target)
            // Publish the choice without changing the transfer if the settings write fails.
            mutableState.update { it + (profileId to updated) }
            runCatching { savePayload(profileId, json.encodeToString(updated)) }.isSuccess
        }
}

internal val DownloadSizeTargets = DownloadSizeTargetStore()

internal suspend fun recordDownloadSizeTarget(
    profileId: Int?,
    downloadId: String,
    preference: DownloadSizePreference?,
    runtimeMinutes: Int?,
    movie: Boolean,
) {
    val owner = profileId ?: return
    val range = preference?.range(runtimeMinutes, movie) ?: return
    if (!DownloadSizeTargets.record(owner, downloadId, DownloadSizeTarget(range.maxBytes))) {
        NuvioToastController.show(getString(Res.string.downloads_size_notice_not_saved))
    }
}

internal suspend fun recordTripDownloadSizeTarget(
    profileId: Int?,
    downloadId: String,
    planned: TripPlannedEpisode,
    defaults: SeasonDownloadDefaults,
) = recordDownloadSizeTarget(profileId, downloadId, defaults.sizePreference, planned.effectiveRuntimeMinutes, false)
