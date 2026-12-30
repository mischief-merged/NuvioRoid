package com.nuvio.app.features.downloads

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.PlatformModalBackHandler
import com.nuvio.app.core.ui.nuvioFocusBorder
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** How many downloads the turn-on preview names before it says "+N more". */
internal const val MakeRoomPreviewShown = 8

private const val DayMs = 24L * 60 * 60 * 1_000L

/** How long ago something was watched, in the unit a person would use. */
internal sealed interface WatchedAgo {
    data object Unknown : WatchedAgo
    data object Today : WatchedAgo
    data class Days(val count: Int) : WatchedAgo
    data class Weeks(val count: Int) : WatchedAgo
    data class Months(val count: Int) : WatchedAgo
}

internal fun watchedAgo(watchedAtEpochMs: Long?, nowEpochMs: Long): WatchedAgo {
    if (watchedAtEpochMs == null) return WatchedAgo.Unknown
    val days = ((nowEpochMs - watchedAtEpochMs) / DayMs).coerceAtLeast(0L)
    return when {
        days < 1 -> WatchedAgo.Today
        days < 14 -> WatchedAgo.Days(days.toInt())
        days < 60 -> WatchedAgo.Weeks((days / 7).toInt())
        else -> WatchedAgo.Months((days / 30).toInt())
    }
}

@Composable
private fun watchedAgoLabel(ago: WatchedAgo): String = when (ago) {
    WatchedAgo.Unknown -> stringResource(Res.string.settings_make_room_watched)
    WatchedAgo.Today -> stringResource(Res.string.settings_make_room_watched_today)
    is WatchedAgo.Days -> pluralStringResource(Res.plurals.settings_make_room_watched_days_ago, ago.count, ago.count)
    is WatchedAgo.Weeks -> pluralStringResource(Res.plurals.settings_make_room_watched_weeks_ago, ago.count, ago.count)
    is WatchedAgo.Months -> pluralStringResource(Res.plurals.settings_make_room_watched_months_ago, ago.count, ago.count)
}

@Composable
private fun previewName(item: DownloadItem): String {
    val season = item.seasonNumber
    val episode = item.episodeNumber
    return if (season != null && episode != null) {
        stringResource(Res.string.settings_make_room_confirm_episode, item.title, season, episode)
    } else {
        item.title
    }
}

/**
 * Asked before make room is turned on, so the user sees what it would move to the Trash right now,
 * or why it would move nothing. [plan] is null while it is still being worked out.
 */
@Composable
internal fun MakeRoomPreviewDialog(
    plan: MakeRoomPlan?,
    nowEpochMs: Long,
    onTurnOn: () -> Unit,
    onDismiss: () -> Unit,
) {
    PlatformModalBackHandler(onDismiss = onDismiss)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.settings_make_room_confirm_title)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(Res.string.settings_make_room_confirm_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = stringResource(Res.string.settings_make_room_confirm_now),
                    style = MaterialTheme.typography.titleSmall,
                )
                // Announced when the check finishes, so a screen reader hears the result.
                Column(
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
                    when {
                        plan == null -> Text(
                            text = stringResource(Res.string.settings_make_room_confirm_checking),
                            style = MaterialTheme.typography.bodyMedium,
                            color = secondary,
                        )
                        plan.candidates.isNotEmpty() -> {
                            plan.candidates.take(MakeRoomPreviewShown).forEach { entry ->
                                Text(
                                    text = stringResource(
                                        Res.string.settings_make_room_confirm_row,
                                        previewName(entry.item),
                                        formatBytes(entry.sizeBytes),
                                        watchedAgoLabel(watchedAgo(entry.watchedAtEpochMs, nowEpochMs)),
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val more = plan.candidates.size - MakeRoomPreviewShown
                            if (more > 0) {
                                Text(
                                    text = stringResource(Res.string.settings_make_room_confirm_more, more),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = secondary,
                                )
                            }
                            Text(
                                text = stringResource(Res.string.settings_make_room_confirm_total, formatBytes(plan.bytesToFree)),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                        else -> Text(
                            text = stringResource(
                                when (plan.blockedReason) {
                                    MakeRoomBlockedReason.NothingWatched -> Res.string.settings_make_room_confirm_nothing_watched
                                    MakeRoomBlockedReason.NotEnough -> Res.string.settings_make_room_confirm_not_enough
                                    null -> Res.string.settings_make_room_confirm_nothing_needed
                                },
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = secondary,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                // Turning on waits for the list, so nobody agrees to something they have not seen.
                enabled = plan != null,
                onClick = onTurnOn,
                modifier = Modifier.nuvioFocusBorder(ButtonDefaults.textShape),
            ) {
                Text(stringResource(Res.string.settings_make_room_confirm_turn_on))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.nuvioFocusBorder(ButtonDefaults.textShape),
            ) {
                Text(stringResource(Res.string.action_cancel))
            }
        },
    )
}

/** The one line the storage area shows when make room is on but could not move anything. */
@Composable
internal fun makeRoomBlockedLine(reason: MakeRoomBlockedReason): String = stringResource(
    when (reason) {
        MakeRoomBlockedReason.NothingWatched -> Res.string.downloads_storage_make_room_nothing_watched
        MakeRoomBlockedReason.NotEnough -> Res.string.downloads_storage_make_room_not_enough
    },
)
