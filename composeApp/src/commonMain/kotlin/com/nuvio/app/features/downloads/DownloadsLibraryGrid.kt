package com.nuvio.app.features.downloads

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.Chip
import com.nuvio.app.core.ui.LocalPosterClickAnchor
import com.nuvio.app.core.ui.Menu
import com.nuvio.app.core.ui.MenuItem
import com.nuvio.app.core.ui.NuvioAsyncImage
import com.nuvio.app.core.ui.NuvioCardDepthSurface
import com.nuvio.app.core.ui.NuvioDesktopImageScaling
import com.nuvio.app.core.ui.NuvioPosterWatchedOverlay
import com.nuvio.app.core.ui.NuvioProgressBar
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.nuvioCardDepth
import com.nuvio.app.core.ui.nuvioFocusBorder
import com.nuvio.app.core.ui.posterCardClickable
import com.nuvio.app.core.ui.posterGridColumnCountForViewport
import com.nuvio.app.core.ui.rememberAnimatedArtworkAnimation
import com.nuvio.app.core.ui.rememberCardImageModel
import com.nuvio.app.core.ui.rememberPosterCardStyleUiState
import com.nuvio.app.features.viewingtime.FinishTimeLabel
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_delete
import nuvio.composeapp.generated.resources.action_play
import nuvio.composeapp.generated.resources.cw_action_go_to_details
import nuvio.composeapp.generated.resources.downloads_play_next_episode
import nuvio.composeapp.generated.resources.downloads_auto_keep
import nuvio.composeapp.generated.resources.downloads_check_again
import nuvio.composeapp.generated.resources.downloads_cover_attention_count
import nuvio.composeapp.generated.resources.downloads_cover_open_show
import nuvio.composeapp.generated.resources.downloads_cover_open_show_description
import nuvio.composeapp.generated.resources.downloads_cover_show_in_list
import nuvio.composeapp.generated.resources.downloads_cover_status_description
import nuvio.composeapp.generated.resources.downloads_cover_episodes_size
import nuvio.composeapp.generated.resources.downloads_episodes
import nuvio.composeapp.generated.resources.downloads_kept
import nuvio.composeapp.generated.resources.downloads_library_view_covers
import nuvio.composeapp.generated.resources.downloads_library_view_list
import nuvio.composeapp.generated.resources.downloads_locate_file
import nuvio.composeapp.generated.resources.downloads_move_to
import nuvio.composeapp.generated.resources.downloads_play_description
import nuvio.composeapp.generated.resources.downloads_row_deletes_in_hours
import nuvio.composeapp.generated.resources.downloads_row_deletes_soon
import nuvio.composeapp.generated.resources.downloads_section_movies
import nuvio.composeapp.generated.resources.downloads_section_shows
import nuvio.composeapp.generated.resources.downloads_undo_keep
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/** How the finished downloads of the library are laid out. */
internal enum class DownloadsLibraryView { Covers, List }

/** The test tag of a control that chooses how the library is laid out: this and the name of the layout. */
internal const val DownloadsLibraryViewTagPrefix = "downloads-library-view-"

/** The test tag of the cover of a movie: this and the id of its download. */
internal const val DownloadsMovieCoverTagPrefix = "downloads-cover-movie-"

/** The test tag of the cover of a show: this and the id of the show. */
internal const val DownloadsShowCoverTagPrefix = "downloads-cover-show-"

/** The test tag of the line of a cover that says what is wrong behind it: this and the id of the cover. */
internal const val DownloadsCoverStatusTagPrefix = "downloads-cover-status-"

private const val CoverAspectRatio = 0.68f
private const val CoverMinimumColumns = 3

/** Covers and List, the chosen one selected. Not [enabled] while the layout is forced, as when selecting. */
@Composable
internal fun DownloadsLibraryViewSwitch(
    view: DownloadsLibraryView,
    onSelect: (DownloadsLibraryView) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DownloadsLibraryView.entries.forEach { option ->
            Chip(
                label = stringResource(
                    when (option) {
                        DownloadsLibraryView.Covers -> Res.string.downloads_library_view_covers
                        DownloadsLibraryView.List -> Res.string.downloads_library_view_list
                    },
                ),
                selected = option == view,
                onClick = { onSelect(option) },
                modifier = Modifier.testTag(DownloadsLibraryViewTagPrefix + option.name).semantics { role = Role.RadioButton },
                enabled = enabled,
            )
        }
    }
}

/**
 * How many covers fit side by side in a screen of [screenSize] pixels, by the rule the other poster
 * grids of the app use. A screen that is not measured yet gets the fewest.
 */
@Composable
internal fun downloadsCoverColumns(screenSize: IntSize): Int {
    val basePosterWidthDp = rememberPosterCardStyleUiState().widthDp
    if (screenSize.width <= 0 || screenSize.height <= 0) return CoverMinimumColumns
    val density = LocalDensity.current
    return remember(screenSize, density, basePosterWidthDp) {
        with(density) {
            val width = screenSize.width.toDp()
            val height = screenSize.height.toDp()
            posterGridColumnCountForViewport(width, height, basePosterWidthDp)
        }
    }
}

/**
 * The finished downloads as covers: the movies and then the shows, under the headings of the list
 * and in its order, [columns] covers to a row. What a row of the list can do is in the menu of a cover.
 */
internal fun LazyListScope.downloadsLibraryCovers(
    completed: CompletedGroups,
    columns: Int,
    clock: RowClock,
    watchStatusOf: (DownloadItem) -> DownloadWatchStatus,
    onOpenDetails: ((DownloadItem) -> Unit)?,
    onOpenDownload: (DownloadItem) -> Unit,
    onOpenShow: (String, String) -> Unit,
    onDeleteDownload: (String) -> Unit,
    onCheckAgain: ((DownloadItem) -> Unit)?,
    onShowInList: () -> Unit,
    posterPatternOverride: String?,
    suffix: String,
    onOpenShowPage: ((DownloadItem) -> Unit)? = null,
) {
    val perRow = columns.coerceAtLeast(1)
    if (completed.movies.isNotEmpty()) {
        item(key = "movies-heading$suffix") {
            SectionTitle(stringResource(Res.string.downloads_section_movies))
        }
        items(
            items = completed.movies.chunked(perRow),
            key = { row -> "movie-covers$suffix:${row.first().id}" },
        ) { row ->
            CoverRow(emptyCells = perRow - row.size) { cell ->
                row.forEach { item ->
                    MovieCover(
                        item = item,
                        clock = clock,
                        watchStatus = watchStatusOf(item),
                        onOpenDetails = onOpenDetails,
                        onOpenDownload = onOpenDownload,
                        onDeleteDownload = onDeleteDownload,
                        onCheckAgain = onCheckAgain,
                        onShowInList = onShowInList,
                        posterPatternOverride = posterPatternOverride,
                        modifier = cell,
                    )
                }
            }
        }
    }
    if (completed.shows.isNotEmpty()) {
        item(key = "shows-heading$suffix") {
            SectionTitle(stringResource(Res.string.downloads_section_shows))
        }
        items(
            items = completed.shows.chunked(perRow),
            key = { row -> "show-covers$suffix:${row.first().first.parentMetaId}" },
        ) { row ->
            CoverRow(emptyCells = perRow - row.size) { cell ->
                row.forEach { (cover, episodes) ->
                    ShowCover(
                        cover = cover,
                        episodes = episodes,
                        nextToWatch = completed.nextByShow[cover.parentMetaId],
                        clock = clock,
                        watchStatusOf = watchStatusOf,
                        onOpenShow = onOpenShow,
                        onShowInList = onShowInList,
                        onOpenDownload = onOpenDownload,
                        onOpenShowPage = onOpenShowPage,
                        posterPatternOverride = posterPatternOverride,
                        modifier = cell,
                    )
                }
            }
        }
    }
}

/** One row of covers, each as wide as the others, with room kept for the covers a short row lacks. */
@Composable
private fun CoverRow(emptyCells: Int, covers: @Composable (cell: Modifier) -> Unit) {
    // A cover that is pressed plays or opens a page of this screen: no other page grows out of it.
    CompositionLocalProvider(LocalPosterClickAnchor provides null) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            covers(Modifier.weight(1f))
            repeat(emptyCells.coerceAtLeast(0)) {
                Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

/** Where a download is and what its row would say about it. */
private class CoverState(
    val reachable: Boolean,
    val moving: Boolean,
    val status: DownloadRowStatus,
) {
    /** Whether the row calls this state out: anything but a finished file that passed for the video. */
    val needsAttention: Boolean
        get() = status.phase != DownloadPhase.Completed || status.result == DownloadResult.Suspect
}

private fun coverState(item: DownloadItem, clock: RowClock): CoverState {
    val extras = clock.extras
    val availability = extras?.folderState?.location(extras.locationIdOf(item))?.availability ?: FolderAvailability.Available
    val moving = extras != null && item.id in extras.folderState.movingIds
    return CoverState(
        reachable = availability == FolderAvailability.Available,
        moving = moving,
        // A finished download reads no clock, so none is read here.
        status = downloadRowStatus(
            item, 0L, clock.offline, availability, moving,
            addressRequired = extras != null, runtimeMinutes = clock.runtimeMinutes, limitedBy = clock.limitedBy,
        ),
    )
}

/** What the row of [item] says is wrong with it, in the words of the row. */
@Composable
private fun attentionText(item: DownloadItem, state: CoverState): String =
    if (state.status.phase == DownloadPhase.Completed) {
        state.status.result?.let { stringResource(it.message) }.orEmpty()
    } else {
        statusText(item, state.status)
    }

@Composable
private fun MovieCover(
    item: DownloadItem,
    clock: RowClock,
    watchStatus: DownloadWatchStatus,
    onOpenDetails: ((DownloadItem) -> Unit)?,
    onOpenDownload: (DownloadItem) -> Unit,
    onDeleteDownload: (String) -> Unit,
    onCheckAgain: ((DownloadItem) -> Unit)?,
    onShowInList: () -> Unit,
    posterPatternOverride: String?,
    modifier: Modifier = Modifier,
) {
    val extras = clock.extras
    val state = coverState(item, clock)
    // What lets the row of the list be played lets the cover be played.
    val canPlay = item.isPlayable && state.reachable
    val attention = if (state.needsAttention) attentionText(item, state) else null
    val isKept = item.id in clock.keptDownloadIds
    val name = item.nameForLabels()
    val description = when {
        canPlay && attention != null -> stringResource(
            Res.string.downloads_cover_status_description,
            stringResource(Res.string.downloads_play_description, name),
            attention,
        )
        canPlay -> stringResource(Res.string.downloads_play_description, name)
        attention != null -> stringResource(Res.string.downloads_cover_status_description, name, attention)
        else -> name
    }
    var menuOpen by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        DownloadCover(
            coverId = item.id,
            tag = DownloadsMovieCoverTagPrefix + item.id,
            item = item,
            title = item.title,
            description = description,
            enabled = canPlay,
            onClick = { if (canPlay) onOpenDownload(item) },
            onOpenMenu = { menuOpen = true },
            isWatched = watchStatus.isWatched,
            watchProgress = if (watchStatus.isWatched) 0f else watchStatus.progress,
            attention = attention,
            posterPatternOverride = posterPatternOverride,
        ) {
            Text(
                text = formatBytes(item.sizeOnDiskBytes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (clock.finishEnabled) {
                FinishTimeLabel(clock.remainingById[item.id])
            }
            val removalDueAtEpochMs = clock.removals[item.id]?.dueAtEpochMs
            if (removalDueAtEpochMs != null) {
                // The clock is read only by a cover whose file is about to be deleted.
                val hours = removalHoursLeft(removalDueAtEpochMs, clock.nowEpochMs.value)
                Text(
                    text = if (hours < 1) {
                        stringResource(Res.string.downloads_row_deletes_soon)
                    } else {
                        pluralStringResource(Res.plurals.downloads_row_deletes_in_hours, hours, hours)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isKept) {
                Text(
                    text = stringResource(Res.string.downloads_kept),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Menu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            if (canPlay) {
                CoverMenuItem(stringResource(Res.string.action_play)) {
                    menuOpen = false
                    onOpenDownload(item)
                }
            }
            if (extras != null && state.reachable) {
                CoverMenuItem(stringResource(Res.string.downloads_move_to)) {
                    menuOpen = false
                    extras.onMove(setOf(item.id))
                }
            }
            if (onOpenDetails != null) {
                CoverMenuItem(stringResource(Res.string.cw_action_go_to_details)) {
                    menuOpen = false
                    onOpenDetails(item)
                }
            }
            val onKeep = clock.onKeep
            if (onKeep != null) {
                CoverMenuItem(stringResource(if (isKept) Res.string.downloads_undo_keep else Res.string.downloads_auto_keep)) {
                    menuOpen = false
                    if (isKept) clock.onUndoKeep?.invoke(item.id) else onKeep(item.id)
                }
            }
            if (extras != null && state.status.phase == DownloadPhase.FileNotFound) {
                CoverMenuItem(stringResource(Res.string.downloads_locate_file)) {
                    menuOpen = false
                    extras.onLocateFile(item)
                }
            }
            val result = state.status.result
            if (onCheckAgain != null && (result == DownloadResult.NotChecked || result == DownloadResult.CouldNotCompare)) {
                CoverMenuItem(stringResource(Res.string.downloads_check_again)) {
                    menuOpen = false
                    onCheckAgain(item)
                }
            }
            // While a move has the item it cannot be deleted, as in the list.
            CoverMenuItem(stringResource(Res.string.action_delete), enabled = !state.moving) {
                menuOpen = false
                onDeleteDownload(item.id)
            }
            CoverMenuItem(stringResource(Res.string.downloads_cover_show_in_list)) {
                menuOpen = false
                onShowInList()
            }
        }
    }
}

@Composable
private fun ShowCover(
    cover: DownloadItem,
    episodes: List<DownloadItem>,
    nextToWatch: DownloadItem?,
    clock: RowClock,
    watchStatusOf: (DownloadItem) -> DownloadWatchStatus,
    onOpenShow: (String, String) -> Unit,
    onShowInList: () -> Unit,
    posterPatternOverride: String?,
    modifier: Modifier = Modifier,
    onOpenDownload: (DownloadItem) -> Unit = {},
    onOpenShowPage: ((DownloadItem) -> Unit)? = null,
) {
    val extras = clock.extras
    val playNext = playableNextEpisode(episodes, clock, watchStatusOf)
    val calledOut = remember(episodes, clock) {
        episodes.map { it to coverState(it, clock) }.filter { (_, state) -> state.needsAttention }
    }
    val attention = when (calledOut.size) {
        0 -> null
        1 -> calledOut.first().let { (episode, state) -> attentionText(episode, state) }
        else -> stringResource(Res.string.downloads_cover_attention_count, calledOut.size)
    }
    val openDescription = stringResource(
        Res.string.downloads_cover_open_show_description,
        cover.title,
        pluralStringResource(Res.plurals.downloads_episodes, episodes.size, episodes.size),
    )
    val description = if (attention != null) {
        stringResource(Res.string.downloads_cover_status_description, openDescription, attention)
    } else {
        openDescription
    }
    val allWatched = remember(episodes, watchStatusOf) { episodes.all { watchStatusOf(it).isWatched } }
    var menuOpen by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        DownloadCover(
            coverId = cover.parentMetaId,
            tag = DownloadsShowCoverTagPrefix + cover.parentMetaId,
            item = cover,
            title = cover.title,
            description = description,
            enabled = true,
            onClick = { onOpenShow(cover.parentMetaId, cover.title) },
            onOpenMenu = { menuOpen = true },
            isWatched = allWatched,
            watchProgress = 0f,
            attention = attention,
            posterPatternOverride = posterPatternOverride,
        ) {
            Text(
                // Shorter than the row's line, so it fits under a cover.
                text = stringResource(
                    Res.string.downloads_cover_episodes_size,
                    pluralStringResource(Res.plurals.downloads_episodes, episodes.size, episodes.size),
                    formatBytes(episodes.sumOf { it.moveBytes }),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (clock.finishEnabled) {
                FinishTimeLabel(nextToWatch?.let { clock.remainingById[it.id] })
            }
            if (cover.showKey in clock.keptShowKeys) ShowAlwaysKeptLabel()
        }
        Menu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            CoverMenuItem(stringResource(Res.string.downloads_cover_open_show)) {
                menuOpen = false
                onOpenShow(cover.parentMetaId, cover.title)
            }
            if (playNext != null) {
                CoverMenuItem(stringResource(Res.string.downloads_play_next_episode)) {
                    menuOpen = false
                    onOpenDownload(playNext)
                }
            }
            if (onOpenShowPage != null) {
                CoverMenuItem(stringResource(Res.string.cw_action_go_to_details)) {
                    menuOpen = false
                    onOpenShowPage(cover)
                }
            }
            if (extras != null) {
                CoverMenuItem(stringResource(Res.string.downloads_move_to)) {
                    menuOpen = false
                    extras.onMove(episodes.map { it.id }.toSet())
                }
            }
            AlwaysKeepShowMenuItem(cover.showKey, clock) { menuOpen = false }
            CoverMenuItem(stringResource(Res.string.downloads_cover_show_in_list)) {
                menuOpen = false
                onShowInList()
            }
        }
    }
}

/**
 * The episode "Play next episode" of a show plays: the first one not watched, or the first one when all
 * are. Null where it cannot be played now: not the video, or on a drive that is not connected.
 */
internal fun playableNextEpisode(
    episodes: List<DownloadItem>,
    clock: RowClock,
    watchStatusOf: (DownloadItem) -> DownloadWatchStatus,
): DownloadItem? {
    val next = nextDownloadToWatch(episodes) { watchStatusOf(it).isWatched } ?: return null
    if (next.isPlaceholder || !next.isPlayable) return null
    val extras = clock.extras ?: return next
    val availability = extras.folderState.location(extras.locationIdOf(next))?.availability ?: FolderAvailability.Available
    return next.takeIf { availability == FolderAvailability.Available }
}

@Composable
private fun CoverMenuItem(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    MenuItem(
        text = text,
        onClick = onClick,
        modifier = Modifier.semantics { role = Role.Button },
        enabled = enabled,
    )
}

/**
 * A poster with its title and [details] under it. The poster is the one button of the cover: pressing
 * it runs [onClick], and a long press, a secondary click or the menu key runs [onOpenMenu]. A cover
 * that is not [enabled] keeps its menu and says why in [attention].
 */
@Composable
private fun DownloadCover(
    coverId: String,
    tag: String,
    item: DownloadItem,
    title: String,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
    onOpenMenu: () -> Unit,
    isWatched: Boolean,
    watchProgress: Float,
    attention: String?,
    posterPatternOverride: String?,
    details: @Composable () -> Unit,
) {
    val cornerRadius = rememberPosterCardStyleUiState().cornerRadiusDp.dp
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
    val pattern = posterPatternOverride ?: rememberLibraryPosterPattern()
    val originalPoster = item.posterArtwork()
    val customPoster = remember(item.parentMetaId, item.parentMetaType, pattern) { item.customPosterUrl(pattern) }
    val posterUrl = (customPoster ?: originalPoster)?.takeIf { it.isNotBlank() }
    var imageFailed by remember(posterUrl) { mutableStateOf(false) }
    // The picture is asked for at the size the cover is laid out at, as the other poster grids do.
    val image = posterUrl?.let { rememberCardImageModel(it, originalPoster) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(CoverAspectRatio)
                // The focus border is outside the focus target the click makes, as on the other posters.
                .nuvioFocusBorder(shape)
                .posterCardClickable(
                    onClick = onClick,
                    onLongClick = onOpenMenu,
                    zoomImageUrl = posterUrl,
                    zoomCornerRadius = cornerRadius,
                    hoverScaleEnabled = false,
                    focusId = "downloads_cover_$coverId",
                )
                .semantics {
                    contentDescription = description
                    role = Role.Button
                    if (!enabled) disabled()
                }
                .testTag(tag)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surface)
                .nuvioCardDepth(shape = shape, surface = NuvioCardDepthSurface.Posters)
                .then(image?.modifier ?: Modifier),
            contentAlignment = Alignment.Center,
        ) {
            val request = image?.request
            if (request != null && !imageFailed) {
                NuvioAsyncImage(
                    model = request,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    onError = { imageFailed = true },
                    contentScale = ContentScale.Crop,
                    desktopImageScaling = NuvioDesktopImageScaling.Card,
                    desktopAnimation = rememberAnimatedArtworkAnimation(),
                )
            } else if (image == null || imageFailed) {
                // The name stands in for a picture that is missing or cannot be fetched. The cover
                // is already described and the name is under it, so it is not read out again.
                Text(
                    text = title,
                    modifier = Modifier.padding(horizontal = NuvioTokens.Space.s14).clearAndSetSemantics {},
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (watchProgress > 0f) {
                NuvioProgressBar(
                    progress = watchProgress,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(NuvioTokens.Space.s4),
                    height = NuvioTokens.Space.s3,
                )
            }
            NuvioPosterWatchedOverlay(isWatched = isWatched)
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        details()
        if (attention != null) {
            Text(
                text = attention,
                modifier = Modifier.testTag(DownloadsCoverStatusTagPrefix + coverId).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
