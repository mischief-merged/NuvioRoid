package com.nuvio.app.features.downloads

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_above_size_range
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun DownloadSizeNotice(item: DownloadItem, profileId: Int) = DownloadSizeNotice(listOf(item), profileId)

@Composable
internal fun DownloadSizeNotice(items: List<DownloadItem>, profileId: Int) {
    val targets by DownloadSizeTargets.state.collectAsState()
    LaunchedEffect(profileId, items.map { it.id }) { DownloadSizeTargets.load(profileId) }
    if (items.any { item -> targets[profileId]?.get(item.id)?.isExceededBy(item) == true }) {
        Text(
            text = stringResource(Res.string.downloads_above_size_range),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}
