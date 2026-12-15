package com.nuvio.app.features.downloads

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.ui.draw.clip
import com.nuvio.app.core.ui.NuvioPosterCard
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.shape.RoundedCornerShape
import com.nuvio.app.core.ui.nuvioFocusBorder
import com.nuvio.app.core.ui.NuvioSectionLabel
import com.nuvio.app.core.ui.NuvioStatusModal
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.components.AutoDownloadDialog
import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** Which parts of [AutoDownloadSection] are drawn. */
internal enum class AutoDownloadSectionPart {
    /** The rules, what is about to be deleted and what was deleted, and nothing when there is none of them. */
    All,

    /** The rules and what is about to be deleted. Always drawn: with no rule it says how to add one. */
    Rules,

    /** What was deleted recently, without a heading. Always drawn: with nothing deleted it says so. */
    RecentlyDeleted,
}

/**
 * The shows with an automatic-download rule, each with what its last check found, and a button
 * that checks them all now. Shows nothing when there is no rule.
 */
@Composable
internal fun AutoDownloadSection(
    modifier: Modifier = Modifier,
    controller: AutoDownloadController = AutoDownloads,
    profileId: Int = ProfileRepository.activeProfileId,
    downloads: StateFlow<DownloadsUiState> = DownloadsRepository.uiState,
    nowEpochMs: () -> Long = { DownloadsClock.nowEpochMs() },
    /** Opens the page of the show of a rule. Null where that is not possible: the dialog does not offer it. */
    onGoToShow: ((AutoDownloadRule) -> Unit)? = null,
    part: AutoDownloadSectionPart = AutoDownloadSectionPart.All,
) {
    val showRules = part != AutoDownloadSectionPart.RecentlyDeleted
    val showRecent = part != AutoDownloadSectionPart.Rules
    val rules by controller.rules.collectAsState()
    val statuses by controller.statuses.collectAsState()
    val removals by controller.removals.collectAsState()
    val recentlyDeleted by controller.recentlyDeleted.collectAsState()
    val downloadsState by downloads.collectAsState()
    if (
        part == AutoDownloadSectionPart.All && !autoDownloadSectionShown(
            hasRules = rules.isNotEmpty(),
            hasAutoDownloads = downloadsState.items.any { it.autoDownloadRuleKey != null },
            hasRecentlyDeleted = recentlyDeletedShown(recentlyDeleted, nowEpochMs()).isNotEmpty(),
        )
    ) {
        return
    }
    val tokens = MaterialTheme.nuvio
    val checkingText = stringResource(Res.string.downloads_auto_checking_toast)
    val checkNowText = stringResource(Res.string.downloads_auto_check_now)
    // The rule whose dialog is open, with the profile it was opened for.
    var ruleToEdit by remember { mutableStateOf<Pair<Int, String>?>(null) }
    // The episode "Delete now" asks about, with the profile it was pressed for, until it is answered.
    var deletionToConfirm by remember { mutableStateOf<Pair<Int, DownloadItem>?>(null) }
    val pending = removals.filterNot { it.isSurpriseSkip }.mapNotNull { removal ->
        downloadsState.items.firstOrNull { it.id == removal.downloadId }?.let { removal to it }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = NuvioTokens.Space.s14, vertical = NuvioTokens.Space.s8),
        verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
    ) {
        if (showRules) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Under the screen's own Auto-download control the heading names what is listed, not the section again.
                NuvioSectionLabel(
                    text = stringResource(
                        if (part == AutoDownloadSectionPart.Rules) Res.string.downloads_section_shows else Res.string.downloads_auto_section_title,
                    ),
                    modifier = Modifier.semantics { heading() },
                )
                TextButton(
                    modifier = Modifier.semantics { contentDescription = checkNowText }.nuvioFocusBorder(ButtonDefaults.textShape),
                    onClick = {
                        controller.checkNow()
                        NuvioToastController.show(checkingText)
                    },
                ) {
                    Text(text = checkNowText, style = MaterialTheme.typography.labelLarge)
                }
            }
            if (rules.isEmpty()) {
                Text(
                    text = stringResource(Res.string.downloads_auto_no_rules),
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.colors.textMuted,
                )
            }
            rules.forEach { rule ->
                val actionLabel = stringResource(Res.string.downloads_auto_rule_action, rule.title)
                // A card like the other rows of the screen, with the show's cover.
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .nuvioFocusBorder(MaterialTheme.shapes.medium)
                        .clip(MaterialTheme.shapes.medium)
                        // One button: the show, its count and what the last check found are read together,
                        // and the action says what pressing it does.
                        .clickable(onClickLabel = actionLabel, role = Role.Button) { ruleToEdit = profileId to rule.key },
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val art = rule.poster ?: rule.background
                        if (art != null) {
                            NuvioPosterCard(
                                title = rule.title,
                                imageUrl = art,
                                fallbackImageUrl = rule.background,
                                modifier = Modifier.width(NuvioTokens.Space.s48),
                                showTitleBelow = false,
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s2),
                        ) {
                            Text(
                                text = rule.title,
                                style = MaterialTheme.typography.titleMedium,
                                color = tokens.colors.textPrimary,
                            )
                            Text(
                                text = stringResource(
                                    Res.string.downloads_auto_rule_summary,
                                    autoDownloadPartsLabel(rule),
                                    autoDownloadStatusLabel(statuses[rule.key] ?: AutoDownloadStatus.NotChecked),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.colors.textMuted,
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        // Read again every minute, so the hours left stay right while the screen is open.
        val now by produceState(initialValue = nowEpochMs()) {
            while (true) {
                delay(MillisPerMinute)
                value = nowEpochMs()
            }
        }
        if (showRules && pending.isNotEmpty()) {
            NuvioSectionLabel(
                text = stringResource(Res.string.downloads_auto_pending_heading),
                modifier = Modifier
                    .padding(top = NuvioTokens.Space.s8)
                    .semantics { heading() },
            )
            pending.forEach { (removal, item) ->
                val season = item.seasonNumber ?: 0
                val episode = item.episodeNumber ?: 0
                val hoursLeft = removalHoursLeft(removal.dueAtEpochMs, now)
                val due = if (hoursLeft < 1) {
                    stringResource(Res.string.downloads_auto_pending_soon)
                } else {
                    pluralStringResource(Res.plurals.downloads_auto_pending_in_hours, hoursLeft, hoursLeft)
                }
                val keepDescription = if (item.isEpisode) stringResource(Res.string.downloads_auto_keep_description, item.title, season, episode)
                else stringResource(Res.string.downloads_keep_description, item.title)
                val deleteDescription = if (item.isEpisode) stringResource(Res.string.downloads_auto_delete_now_description, item.title, season, episode)
                else stringResource(Res.string.downloads_movie_delete_now_description, item.title)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (item.isEpisode) stringResource(Res.string.downloads_auto_pending_row, item.title, season, episode, due)
                        else stringResource(Res.string.downloads_movie_removal_row, item.title, due),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.colors.textPrimary,
                    )
                    TextButton(
                        modifier = Modifier.semantics { contentDescription = keepDescription }.nuvioFocusBorder(ButtonDefaults.textShape),
                        onClick = { controller.keepDownload(profileId, item.id) },
                    ) {
                        Text(text = stringResource(Res.string.downloads_auto_keep), style = MaterialTheme.typography.labelLarge)
                    }
                    TextButton(
                        modifier = Modifier.semantics { contentDescription = deleteDescription }.nuvioFocusBorder(ButtonDefaults.textShape),
                        onClick = { deletionToConfirm = profileId to item },
                    ) {
                        Text(text = stringResource(Res.string.downloads_auto_delete_now), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
        val recent = recentlyDeletedShown(recentlyDeleted, now)
        if (part == AutoDownloadSectionPart.RecentlyDeleted && recent.isEmpty()) {
            Text(
                text = stringResource(Res.string.downloads_recent_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.colors.textMuted,
            )
        }
        if (showRecent && recent.isNotEmpty()) {
            if (part == AutoDownloadSectionPart.All) {
                NuvioSectionLabel(
                    text = stringResource(Res.string.downloads_auto_recent_heading),
                    modifier = Modifier
                        .padding(top = NuvioTokens.Space.s8)
                        .semantics { heading() },
                )
            }
            recent.forEach { entry ->
                val days = daysSinceDeleted(entry, now)
                val ago = when (entry.reason) {
                    DeletedDownloadReason.AfterWatching -> if (days < 1) {
                        stringResource(Res.string.downloads_auto_recent_today)
                    } else {
                        pluralStringResource(Res.plurals.downloads_auto_recent_days_ago, days, days)
                    }
                    DeletedDownloadReason.CleanedUp -> if (days < 1) {
                        stringResource(Res.string.downloads_recent_cleaned_up_today)
                    } else {
                        pluralStringResource(Res.plurals.downloads_recent_cleaned_up_days_ago, days, days)
                    }
                    DeletedDownloadReason.MadeRoom -> if (days < 1) {
                        stringResource(Res.string.downloads_recent_made_room_today)
                    } else {
                        pluralStringResource(Res.plurals.downloads_recent_made_room_days_ago, days, days)
                    }
                    DeletedDownloadReason.Skipped -> if (days < 1) {
                        stringResource(Res.string.downloads_recent_skipped_today)
                    } else {
                        pluralStringResource(Res.plurals.downloads_recent_skipped_days_ago, days, days)
                    }
                }
                val entryLabel = entry.restorableItem?.nameForLabels()
                    ?: if (entry.seasonNumber == null || entry.episodeNumber == null) {
                        entry.title
                    } else {
                        "${entry.title} S${entry.seasonNumber}E${entry.episodeNumber}"
                    }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (entry.seasonNumber == null || entry.episodeNumber == null) {
                            stringResource(Res.string.downloads_movie_removal_row, entry.title, ago)
                        } else stringResource(
                            Res.string.downloads_auto_recent_row,
                            entry.title,
                            entry.seasonNumber,
                            entry.episodeNumber,
                            ago,
                        ),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.colors.textPrimary,
                    )
                    if (entry.canUndo) {
                        val undoDescription = stringResource(Res.string.downloads_undo_deleted_description, entryLabel)
                        TextButton(
                            modifier = Modifier.semantics { contentDescription = undoDescription }.nuvioFocusBorder(ButtonDefaults.textShape),
                            onClick = { controller.undoDeletedDownload(profileId, entry) },
                        ) {
                            Text(
                                text = stringResource(Res.string.downloads_undo),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
            }
        }
    }

    ruleToEdit?.let { (editProfileId, ruleKey) ->
        val editedRule = rules.firstOrNull { it.key == ruleKey }
        if (editedRule == null) {
            ruleToEdit = null
        } else {
            AutoDownloadDialog(
                meta = MetaDetails(
                    id = editedRule.parentMetaId,
                    type = editedRule.parentMetaType,
                    name = editedRule.title,
                    poster = editedRule.poster,
                    background = editedRule.background,
                    logo = editedRule.logo,
                ),
                rule = editedRule,
                profileId = editProfileId,
                controller = controller,
                onDismiss = { ruleToEdit = null },
                onGoToShow = onGoToShow?.let { goToShow -> { goToShow(editedRule) } },
            )
        }
    }

    deletionToConfirm?.let { (confirmProfileId, item) ->
        NuvioStatusModal(
            title = stringResource(if (item.isEpisode) Res.string.downloads_auto_delete_now_title else Res.string.downloads_movie_delete_now_title),
            message = if (!item.isEpisode) stringResource(
                if (controller.usesSystemTrash) Res.string.downloads_movie_delete_now_message_trash
                else Res.string.downloads_movie_delete_now_message_held,
                item.title,
            ) else stringResource(
                if (controller.usesSystemTrash) {
                    Res.string.downloads_auto_delete_now_message_trash
                } else {
                    Res.string.downloads_auto_delete_now_message_held
                },
                item.title,
                item.seasonNumber ?: 0,
                item.episodeNumber ?: 0,
            ),
            isVisible = true,
            destructive = true,
            confirmText = stringResource(Res.string.downloads_auto_delete_now),
            dismissText = stringResource(Res.string.action_cancel),
            onConfirm = {
                controller.deleteDownloadNow(confirmProfileId, item.id)
                deletionToConfirm = null
            },
            onDismiss = { deletionToConfirm = null },
        )
    }
}

private const val MillisPerMinute = 60_000L

/**
 * Whether the auto-download section is on the Downloads screen. It is when a rule exists, and also
 * when automatic downloads still exist or were deleted recently, so the history stays reachable
 * after the last rule is off. The storage limit lives on the storage summary, so a changed limit
 * alone does not keep this section on screen above the list.
 */
internal fun autoDownloadSectionShown(
    hasRules: Boolean,
    hasAutoDownloads: Boolean,
    hasRecentlyDeleted: Boolean,
): Boolean = hasRules || hasAutoDownloads || hasRecentlyDeleted

@Composable
internal fun autoDownloadStorageLimitLabel(limitGb: Int?): String =
    if (limitGb == null) {
        stringResource(Res.string.downloads_auto_storage_limit_none)
    } else {
        stringResource(Res.string.downloads_auto_storage_limit_value, limitGb)
    }

@Composable
internal fun autoDownloadStatusLabel(status: AutoDownloadStatus): String = stringResource(
    when (status) {
        AutoDownloadStatus.NotChecked -> Res.string.downloads_auto_status_not_checked
        AutoDownloadStatus.Checking -> Res.string.downloads_auto_status_checking
        AutoDownloadStatus.UpToDate -> Res.string.downloads_auto_status_up_to_date
        AutoDownloadStatus.Pending -> Res.string.downloads_auto_status_pending
        AutoDownloadStatus.Downloading -> Res.string.downloads_auto_status_downloading
        AutoDownloadStatus.Paused -> Res.string.downloads_auto_status_paused
        AutoDownloadStatus.CouldNotCheck -> Res.string.downloads_auto_status_could_not_check
        AutoDownloadStatus.NoSource -> Res.string.downloads_auto_status_no_source
        AutoDownloadStatus.PrivateSourcesSkipped -> Res.string.downloads_auto_status_private_sources
        AutoDownloadStatus.Failed -> Res.string.downloads_auto_status_failed
        AutoDownloadStatus.Stopped -> Res.string.downloads_auto_status_stopped
        AutoDownloadStatus.StorageLimitReached -> Res.string.downloads_auto_status_storage_limit
        AutoDownloadStatus.FolderNotConnected -> Res.string.downloads_auto_status_folder_not_connected
        AutoDownloadStatus.LowDiskSpace -> Res.string.downloads_auto_status_low_disk_space
    },
)

@Composable
private fun autoDownloadPartsLabel(rule: AutoDownloadRule): String {
    val mix = rule.mix
    if (mix == null) {
        val label = stringResource(if (rule.scope == AutoDownloadScope.NextUnwatched) Res.string.downloads_auto_scope_next else Res.string.downloads_auto_scope_latest)
        return stringResource(Res.string.downloads_auto_part_count, label, rule.keepCount)
    }
    return listOf(
        stringResource(Res.string.downloads_auto_part_count, stringResource(Res.string.downloads_auto_scope_next), mix.nextUnwatched),
        stringResource(Res.string.downloads_auto_part_count, stringResource(Res.string.downloads_auto_scope_latest), mix.latestReleased),
        stringResource(Res.string.downloads_auto_part_count, stringResource(Res.string.downloads_auto_random), mix.randomRewatch),
    ).joinToString(" · ")
}
