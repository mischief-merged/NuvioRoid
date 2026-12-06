package com.nuvio.app.features.downloads

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
import com.nuvio.app.core.ui.DialogOption
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun downloadProfileName(profile: DownloadProfile): String = profile.name.ifBlank {
    stringResource(when (profile.id) {
        "laptop" -> Res.string.download_profile_laptop
        "tv" -> Res.string.download_profile_tv
        "best" -> Res.string.download_profile_best
        else -> Res.string.download_profile_custom
    })
}

@Composable
internal fun downloadProfileSize(profile: DownloadProfile, runtimeMinutes: Int?, movie: Boolean): String {
    val range = profile.choices.sizePreference?.range(runtimeMinutes, movie)
    return if (range != null) {
        stringResource(Res.string.download_profile_size_range, formatBytes(range.minBytes), formatBytes(range.maxBytes))
    } else {
        stringResource(if (profile.choices.sizePreference?.largestFirst == true) Res.string.download_profile_best_size else Res.string.download_profile_size_unknown)
    }
}

@Composable
internal fun DownloadProfileRows(
    profiles: List<DownloadProfile>,
    selectedId: String,
    onSelect: (String) -> Unit,
    runtimeMinutes: Int? = null,
    movie: Boolean = false,
    previewSizes: Map<String, Long> = emptyMap(),
    enabled: Boolean = true,
) {
    Column(Modifier.selectableGroup()) {
        profiles.forEach { profile ->
            val size = previewSizes[profile.id]
            val above = size != null && profile.choices.sizePreference?.isAbove(size, runtimeMinutes, movie) == true
            val estimate = if (size == null) downloadProfileSize(profile, runtimeMinutes, movie) else stringResource(
                if (above) Res.string.download_profile_size_above else Res.string.download_profile_size_about, formatBytes(size),
            )
            DialogOption(
                text = downloadProfileName(profile),
                description = if (movie) estimate else stringResource(Res.string.download_profile_per_episode, estimate),
                selected = profile.id == selectedId,
                enabled = enabled,
                onClick = { onSelect(profile.id) },
            )
        }
    }
}
