package com.nuvio.app.features.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.details.components.DownloadChoiceDialog
import com.nuvio.app.features.downloads.AutoDownloadController
import com.nuvio.app.features.downloads.AutoDownloadStore
import com.nuvio.app.features.downloads.AutoDownloads
import com.nuvio.app.features.downloads.DownloadsClock
import com.nuvio.app.features.downloads.MakeRoomPlan
import com.nuvio.app.features.downloads.MakeRoomPreviewDialog
import com.nuvio.app.features.downloads.autoDownloadStorageLimitLabel
import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.coroutines.CancellationException
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun TotalStorageLimitSetting(
    isTablet: Boolean,
    controller: AutoDownloadController = AutoDownloads,
    profileId: Int = ProfileRepository.activeProfileId,
) {
    LaunchedEffect(profileId) {
        if (controller === AutoDownloads) AutoDownloads.onProfileChanged()
    }
    val selected by controller.totalStorageLimitGb.collectAsStateWithLifecycle()
    var showDialog by remember(profileId) { mutableStateOf(false) }
    val title = stringResource(Res.string.downloads_total_storage_limit)
    SettingsNavigationRow(
        title = title,
        description = stringResource(Res.string.downloads_total_storage_limit_description),
        isTablet = isTablet,
        trailingContent = {
            Text(
                text = autoDownloadStorageLimitLabel(selected),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.nuvio.colors.textSecondary,
            )
        },
        onClick = { showDialog = true },
    )
    if (showDialog) {
        DownloadChoiceDialog(
            title = title,
            options = AutoDownloadStore.totalStorageLimitOptionsGb,
            selected = selected,
            label = { autoDownloadStorageLimitLabel(it) },
            onSelect = {
                controller.setTotalStorageLimit(profileId, it)
                showDialog = false
            },
            onDismiss = { showDialog = false },
        )
    }
}

@Composable
internal fun AutoDownloadStorageLimitSetting(
    isTablet: Boolean,
    controller: AutoDownloadController = AutoDownloads,
    profileId: Int = ProfileRepository.activeProfileId,
) {
    LaunchedEffect(profileId) {
        if (controller === AutoDownloads) AutoDownloads.onProfileChanged()
    }
    val selected by controller.storageLimitGb.collectAsStateWithLifecycle()
    var showDialog by remember(profileId) { mutableStateOf(false) }
    val title = stringResource(Res.string.downloads_auto_storage_limit)
    SettingsNavigationRow(
        title = title,
        description = stringResource(Res.string.downloads_auto_storage_limit_description),
        isTablet = isTablet,
        trailingContent = {
            Text(
                text = autoDownloadStorageLimitLabel(selected),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.nuvio.colors.textSecondary,
            )
        },
        onClick = { showDialog = true },
    )
    if (showDialog) {
        DownloadChoiceDialog(
            title = title,
            options = AutoDownloadStore.storageLimitOptionsGb,
            selected = selected,
            label = { autoDownloadStorageLimitLabel(it) },
            onSelect = {
                controller.setStorageLimit(profileId, it)
                showDialog = false
            },
            onDismiss = { showDialog = false },
        )
    }
}

@Composable
internal fun MakeRoomAutomaticallySetting(
    isTablet: Boolean,
    controller: AutoDownloadController = AutoDownloads,
    profileId: Int = ProfileRepository.activeProfileId,
    nowEpochMs: () -> Long = { DownloadsClock.nowEpochMs() },
) {
    LaunchedEffect(profileId) {
        if (controller === AutoDownloads) AutoDownloads.onProfileChanged()
    }
    val enabled by controller.makeRoomAutomatically.collectAsStateWithLifecycle()
    val supported = controller.usesUndoableSystemTrash
    // The profile the turn-on question was asked for, so a profile change while it is open does not
    // turn it on for the new one. Null when no question is open.
    var askingProfileId by remember(profileId) { mutableStateOf<Int?>(null) }
    var plan by remember(profileId) { mutableStateOf<MakeRoomPlan?>(null) }
    SettingsSwitchRow(
        title = stringResource(Res.string.settings_make_room_title),
        description = stringResource(
            if (supported) {
                Res.string.settings_make_room_description
            } else {
                Res.string.settings_make_room_unavailable_description
            },
        ),
        checked = enabled && supported,
        enabled = supported,
        isTablet = isTablet,
        onCheckedChange = { on ->
            if (!supported) return@SettingsSwitchRow
            if (on) {
                // Show what it would move first; only "Turn on" in the question turns it on.
                plan = null
                askingProfileId = profileId
            } else {
                controller.setMakeRoomAutomatically(profileId, false)
            }
        },
    )
    val asking = askingProfileId
    if (asking != null) {
        LaunchedEffect(asking) {
            plan = try {
                controller.previewMakeRoom(asking)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed check still lets the user decide; it just cannot list anything.
                MakeRoomPlan.Nothing
            }
        }
        MakeRoomPreviewDialog(
            plan = plan,
            nowEpochMs = nowEpochMs(),
            onTurnOn = {
                controller.setMakeRoomAutomatically(asking, true)
                askingProfileId = null
            },
            onDismiss = { askingProfileId = null },
        )
    }
}
