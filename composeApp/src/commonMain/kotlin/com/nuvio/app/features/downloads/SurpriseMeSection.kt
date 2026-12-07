package com.nuvio.app.features.downloads

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.nuvioFocusBorder
import com.nuvio.app.core.ui.NuvioSectionLabel
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.components.AutoDownloadDialog
import com.nuvio.app.features.details.components.DownloadChoiceDialog
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.settings.SettingsSwitchRow
import kotlinx.coroutines.flow.StateFlow
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun SurpriseMeSection(
    modifier: Modifier = Modifier,
    controller: SurpriseMeController = SurpriseMe,
    autoDownloads: AutoDownloadController = AutoDownloads,
    profileId: Int = ProfileRepository.activeProfileId,
    downloads: StateFlow<DownloadsUiState> = DownloadsRepository.uiState,
    onOpenDownload: (DownloadItem) -> Unit = {},
) {
    val enabled by controller.enabled.collectAsState()
    val targetCount by controller.targetCount.collectAsState()
    val picks by controller.picks.collectAsState()
    val status by controller.status.collectAsState()
    val offer by controller.autoDownloadOffer.collectAsState()
    val downloadsState by downloads.collectAsState()
    val autoRules by autoDownloads.rules.collectAsState()

    val tokens = MaterialTheme.nuvio
    val checkNowText = stringResource(Res.string.downloads_auto_check_now)
    val checkingToastText = stringResource(Res.string.downloads_surprise_checking_toast)
    val switchTitle = stringResource(Res.string.downloads_surprise_switch_title)
    val switchDescription = stringResource(Res.string.downloads_surprise_switch_description)

    var countPickerProfileId by remember { mutableStateOf<Int?>(null) }
    var offerDialogProfileId by remember { mutableStateOf<Pair<Int, SurpriseSeriesAutoDownloadOffer>?>(null) }

    val itemsById = remember(downloadsState.items) { downloadsState.items.associateBy { it.id } }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = NuvioTokens.Space.s14, vertical = NuvioTokens.Space.s8),
        verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NuvioSectionLabel(
                text = stringResource(Res.string.downloads_surprise_title),
                modifier = Modifier.semantics { heading() },
            )
            if (enabled) {
                TextButton(
                    modifier = Modifier.semantics { contentDescription = checkNowText }.nuvioFocusBorder(ButtonDefaults.textShape),
                    onClick = {
                        controller.checkNow()
                        NuvioToastController.show(checkingToastText)
                    },
                ) {
                    Text(text = checkNowText, style = MaterialTheme.typography.labelLarge)
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(tokens.shapes.compactCard)
                .background(tokens.colors.textPrimary.copy(alpha = tokens.opacity.subtle))
                .clearAndSetSemantics {
                    contentDescription = switchTitle
                    text = AnnotatedString(switchDescription)
                    role = Role.Switch
                    toggleableState = ToggleableState(enabled)
                    onClick {
                        controller.setEnabled(profileId, !enabled)
                        true
                    }
                },
        ) {
            SettingsSwitchRow(
                title = switchTitle,
                description = switchDescription,
                checked = enabled,
                isTablet = false,
                horizontalPadding = NuvioTokens.Space.s14,
                onCheckedChange = { controller.setEnabled(profileId, it) },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = pluralStringResource(Res.plurals.downloads_surprise_count_option, targetCount, targetCount),
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.colors.textPrimary,
            )
            TextButton(modifier = Modifier.nuvioFocusBorder(ButtonDefaults.textShape), onClick = { countPickerProfileId = profileId }) {
                Text(
                    text = stringResource(Res.string.downloads_surprise_change_count),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }

        if (enabled) {
            surpriseMeStatusLabel(status)?.let { statusText ->
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.colors.textMuted,
                )
            }
        }

        offer?.let { currentOffer ->
            val alreadyHasRule = autoRules.any {
                it.key == autoDownloadRuleKey(currentOffer.parentMetaType, currentOffer.parentMetaId)
            }
            if (!alreadyHasRule) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(Res.string.downloads_surprise_offer_auto_title, currentOffer.title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                        Text(
                            text = stringResource(
                                Res.string.downloads_surprise_offer_auto_message,
                                currentOffer.seasonNumber,
                                currentOffer.episodeNumber,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(modifier = Modifier.nuvioFocusBorder(ButtonDefaults.textShape), onClick = { offerDialogProfileId = profileId to currentOffer }) {
                                Text(
                                    text = stringResource(Res.string.downloads_surprise_offer_auto_action),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                            TextButton(modifier = Modifier.nuvioFocusBorder(ButtonDefaults.textShape), onClick = { controller.dismissAutoDownloadOffer(profileId) }) {
                                Text(
                                    text = stringResource(Res.string.downloads_surprise_offer_dismiss),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                    }
                }
            }
        }

        picks.forEach { pick ->
            val item = pick.downloadId?.let { itemsById[it] }
            SurprisePickCard(
                pick = pick,
                item = item,
                onWatch = {
                    controller.watchPick(profileId, pick.pickKey)
                    if (item != null && item.isPlayable) {
                        onOpenDownload(item)
                    }
                },
                onSkip = { controller.skipPick(profileId, pick.pickKey) },
                onUndoSkip = { controller.undoSkip(profileId, pick.pickKey) },
                onDeleteNow = { controller.deleteSkippedNow(profileId, pick.pickKey) },
            )
        }
    }

    countPickerProfileId?.let { pickerProfile ->
        DownloadChoiceDialog(
            title = stringResource(Res.string.downloads_surprise_count_title),
            options = SurpriseMeDefaults.countOptions,
            selected = targetCount,
            label = { option -> pluralStringResource(Res.plurals.downloads_surprise_count_option, option, option) },
            onSelect = { count ->
                controller.setTargetCount(pickerProfile, count)
                countPickerProfileId = null
            },
            onDismiss = { countPickerProfileId = null },
        )
    }

    offerDialogProfileId?.let { (dialogProfileId, currentOffer) ->
        AutoDownloadDialog(
            meta = MetaDetails(
                id = currentOffer.parentMetaId,
                type = currentOffer.parentMetaType,
                name = currentOffer.title,
                poster = currentOffer.poster,
                background = currentOffer.background,
                logo = currentOffer.logo,
            ),
            rule = null,
            profileId = dialogProfileId,
            controller = autoDownloads,
            onDismiss = {
                offerDialogProfileId = null
                controller.dismissAutoDownloadOffer(dialogProfileId)
            },
        )
    }
}

@Composable
private fun SurprisePickCard(
    pick: SurprisePick,
    item: DownloadItem?,
    onWatch: () -> Unit,
    onSkip: () -> Unit,
    onUndoSkip: () -> Unit,
    onDeleteNow: () -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    val titleText = if (pick.seasonNumber != null && pick.episodeNumber != null) {
        "${pick.title} • S${pick.seasonNumber} E${pick.episodeNumber}"
    } else {
        pick.title
    }
    val reasonText = surprisePickReasonLabel(pick.reason)
    val statusText = surprisePickStatusLabel(pick, item)
    val watchDescription = stringResource(Res.string.downloads_surprise_watch_description, pick.title)
    val skipDescription = stringResource(Res.string.downloads_surprise_skip_description, pick.title)
    val undoDescription = stringResource(Res.string.downloads_surprise_undo_description, pick.title)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = reasonText,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.colors.textMuted,
                )
            }
            if (pick.status == SurprisePickStatus.PendingSkip) {
                TextButton(
                    modifier = Modifier.semantics { contentDescription = undoDescription }.nuvioFocusBorder(ButtonDefaults.textShape),
                    onClick = onUndoSkip,
                ) {
                    Text(text = stringResource(Res.string.downloads_undo), style = MaterialTheme.typography.labelLarge)
                }
                if (item != null && item.status == DownloadStatus.Completed) {
                    TextButton(modifier = Modifier.nuvioFocusBorder(ButtonDefaults.textShape), onClick = onDeleteNow) {
                        Text(
                            text = stringResource(Res.string.downloads_auto_delete_now),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            } else {
                TextButton(
                    enabled = item?.isPlayable == true,
                    modifier = Modifier.semantics { contentDescription = watchDescription }.nuvioFocusBorder(ButtonDefaults.textShape),
                    onClick = onWatch,
                ) {
                    Text(
                        text = stringResource(Res.string.downloads_surprise_watch),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                TextButton(
                    modifier = Modifier.semantics { contentDescription = skipDescription }.nuvioFocusBorder(ButtonDefaults.textShape),
                    onClick = onSkip,
                ) {
                    Text(
                        text = stringResource(Res.string.downloads_surprise_skip),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

@Composable
internal fun surprisePickReasonLabel(reason: SurprisePickReason): String = when (reason.source) {
    SurprisePickSource.TraktRecommendations -> {
        val detail = reason.detail?.trim()?.takeIf { it.isNotEmpty() }
        if (detail != null) {
            stringResource(Res.string.downloads_surprise_reason_trakt_detail, detail)
        } else {
            stringResource(Res.string.downloads_surprise_reason_trakt)
        }
    }
    SurprisePickSource.Watchlist -> stringResource(Res.string.downloads_surprise_reason_watchlist)
    SurprisePickSource.Library -> stringResource(Res.string.downloads_surprise_reason_library)
}

@Composable
internal fun surprisePickStatusLabel(pick: SurprisePick, item: DownloadItem?): String = when {
    pick.status == SurprisePickStatus.PendingSkip -> stringResource(Res.string.downloads_surprise_pick_removing_soon)
    item == null -> stringResource(Res.string.downloads_surprise_pick_downloading)
    item.status == DownloadStatus.Completed && pick.status == SurprisePickStatus.Kept ->
        stringResource(Res.string.downloads_surprise_pick_kept)
    item.status == DownloadStatus.Completed -> stringResource(Res.string.downloads_surprise_pick_ready)
    item.status == DownloadStatus.Paused -> stringResource(Res.string.downloads_surprise_pick_paused)
    else -> stringResource(Res.string.downloads_surprise_pick_downloading)
}

@Composable
internal fun surpriseMeStatusLabel(status: SurpriseMeStatus): String? = when (status) {
    SurpriseMeStatus.Idle, SurpriseMeStatus.UpToDate -> null
    SurpriseMeStatus.Checking -> stringResource(Res.string.downloads_surprise_status_checking)
    SurpriseMeStatus.WaitingForConnection -> stringResource(Res.string.downloads_surprise_status_connection_hold)
    SurpriseMeStatus.StorageLimitReached -> stringResource(Res.string.downloads_surprise_status_storage_limit)
    SurpriseMeStatus.LowDiskSpace -> stringResource(Res.string.downloads_surprise_status_low_disk_space)
    SurpriseMeStatus.NoPicksAvailable -> stringResource(Res.string.downloads_surprise_status_no_picks)
    SurpriseMeStatus.CouldNotCheck -> stringResource(Res.string.downloads_surprise_status_could_not_check)
}
