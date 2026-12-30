package com.nuvio.app.features.details.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.ui.unit.Dp
import com.nuvio.app.core.ui.backdropControlColor
import com.nuvio.app.core.ui.nuvioFocusBorder
import com.nuvio.app.core.ui.nuvioTooltip
import com.nuvio.app.features.downloads.DownloadStatus
import com.nuvio.app.features.downloads.SeasonBatchEpisode
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import com.nuvio.app.features.downloads.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import com.nuvio.app.core.build.AppFeaturePolicy
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogOption
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.core.ui.Menu
import com.nuvio.app.core.ui.MenuItem
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.debrid.DebridStreamLanguage
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.downloads.AutoDownloadController
import com.nuvio.app.features.downloads.AutoDownloads
import com.nuvio.app.features.downloads.autoDownloadRuleKey
import com.nuvio.app.features.downloads.BatchQuality
import com.nuvio.app.features.downloads.SeasonBatchDownloads
import com.nuvio.app.features.downloads.SeasonBatchProgress
import com.nuvio.app.features.downloads.SeasonBatchRequest
import com.nuvio.app.features.downloads.SeasonBatchStart
import com.nuvio.app.features.downloads.SeasonDownloadChoices
import com.nuvio.app.features.downloads.SeasonDownloadDefaults
import com.nuvio.app.features.downloads.seasonBatchEpisodes
import com.nuvio.app.features.downloads.seasonBatchKey
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.settings.LanguageSelectionDialog
import com.nuvio.app.features.settings.LanguageSelectionOption
import com.nuvio.app.features.watchprogress.CurrentDateProvider
import com.nuvio.app.isDesktop
import kotlinx.coroutines.flow.StateFlow
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.downloads.KeepDownloadingLatestReleased
import com.nuvio.app.features.downloads.isStillAiring
import com.nuvio.app.features.downloads.shouldOfferKeepDownloading
import com.nuvio.app.features.downloads.shouldShowNewEpisodesHint
import com.nuvio.app.features.downloads.showHasDownloads
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Round "Download" control for the hero action row of a series. Desktop only. It opens a menu with
 * two actions.
 *
 * "Download Season N" uses the default profile or opens the profile chooser, then adds every
 * released episode of the season to the normal downloads queue.
 * On a show that is still airing, and that has no automatic-download rule and has not already said
 * no, that same step offers to keep downloading new episodes. "Auto-download" opens the show's rule.
 *
 * The icon shows the season's state: a ring while the season is being added, a check once every
 * released episode is downloaded, and a small badge while the show has an automatic-download rule.
 * Its accessible name stays the same; the state description and the tooltip carry the state.
 */
internal val LocalSeasonDownloadStarter = staticCompositionLocalOf<(SeasonBatchRequest) -> SeasonBatchStart> {
    SeasonBatchDownloads::start
}

/** The size of the hero row's round buttons on desktop. */
internal val SeasonDownloadButtonSize = 56.dp

internal const val SeasonAlwaysKeepShowTag = "season-always-keep-show"

@Composable
internal fun SeasonDownloadButton(
    meta: MetaDetails,
    seasonNumber: Int,
    modifier: Modifier = Modifier,
    size: Dp = SeasonDownloadButtonSize,
    profileId: Int = ProfileRepository.activeProfileId,
    startBatch: (SeasonBatchRequest) -> SeasonBatchStart = LocalSeasonDownloadStarter.current,
    running: StateFlow<Map<String, SeasonBatchProgress>> = SeasonBatchDownloads.running,
    cancelBatch: (parentMetaId: String, seasonNumber: Int) -> Unit = SeasonBatchDownloads::cancel,
    autoDownloads: AutoDownloadController = AutoDownloads,
    /** The show's downloads. Null reads the app's download list. */
    showDownloads: StateFlow<List<DownloadItem>>? = null,
) {
    if (!seasonDownloadOffered(meta)) return

    val tokens = MaterialTheme.nuvio
    val colorScheme = MaterialTheme.colorScheme
    val runningBatches by running.collectAsState()
    val progress = runningBatches[seasonBatchKey(meta.id, seasonNumber)]
    // The open dialog. It keeps the profile it was opened for, so a profile switch while it is open
    // neither replaces what is being edited nor saves it for the other profile.
    var openChoices by remember { mutableStateOf<SeasonDownloadChoices?>(null) }
    val seasonLabel = seasonDownloadLabel(seasonNumber)
    val dialogTitle = stringResource(Res.string.downloads_season_dialog_title, seasonLabel)
    val autoDownloadRules by autoDownloads.rules.collectAsState()
    val ruleKey = autoDownloadRuleKey(meta.type, meta.id)
    val autoDownloadRule = autoDownloadRules.firstOrNull { it.key == ruleKey }
    val declinedKeepDownloading by autoDownloads.declinedKeepDownloading.collectAsState()
    val downloadItems = showDownloadItems(showDownloads)
    val keptShowKeys by autoDownloads.keptShowKeys.collectAsState()
    // The same key downloads of this show carry, so the toggle here and in Downloads agree.
    val showKept = ruleKey in keptShowKeys
    val keepShowLabel = stringResource(
        if (showKept) Res.string.downloads_stop_always_keep_show else Res.string.downloads_always_keep_show,
    )
    val offerKeepDownloading = shouldOfferKeepDownloading(
        stillAiring = meta.isStillAiring(),
        hasRule = autoDownloadRule != null,
        declined = ruleKey in declinedKeepDownloading,
    )
    val today = CurrentDateProvider.todayIsoDate()
    val releasedEpisodes = remember(meta, seasonNumber, today) { meta.seasonBatchEpisodes(seasonNumber, today) }
    val noneReleased = releasedEpisodes.isEmpty()
    val allDownloaded = seasonFullyDownloaded(downloadItems, meta.id, releasedEpisodes)
    var keepNewEpisodes by remember { mutableStateOf(false) }
    val autoDownloadLabel = stringResource(
        if (autoDownloadRule != null) Res.string.downloads_auto_button_on else Res.string.downloads_auto_button,
    )
    val autoDownloadState = stringResource(
        if (autoDownloadRule != null) Res.string.downloads_auto_button_on else Res.string.downloads_auto_button_off,
    )
    // The name stays the same in every state, so assistive technology keeps finding the control.
    val buttonName = stringResource(Res.string.downloads_season_icon_name, seasonLabel)
    val buttonState = when {
        progress != null -> stringResource(Res.string.downloads_season_icon_state_adding, autoDownloadState, progress.finished, progress.total)
        allDownloaded -> stringResource(Res.string.downloads_season_icon_state_all_downloaded, autoDownloadState)
        else -> autoDownloadState
    }
    val baseTooltip = when {
        progress != null -> stringResource(Res.string.downloads_season_icon_adding, seasonLabel, progress.finished, progress.total)
        noneReleased -> stringResource(Res.string.downloads_season_icon_none_released, seasonLabel)
        allDownloaded -> stringResource(Res.string.downloads_season_icon_all_downloaded, seasonLabel)
        else -> buttonName
    }
    val tooltip = if (autoDownloadRule != null) {
        stringResource(Res.string.downloads_season_icon_auto_on_suffix, baseTooltip)
    } else {
        baseTooltip
    }
    val stopLabel = progress?.let { stringResource(Res.string.downloads_season_menu_stop, seasonLabel, it.finished, it.total) }
    val seasonActionLabel = stopLabel ?: stringResource(Res.string.downloads_season_menu_download, seasonLabel)
    var menuOpen by remember { mutableStateOf(false) }
    // The profile the automatic-download dialog was opened for, while it is open.
    var autoDownloadDialogProfileId by remember { mutableStateOf<Int?>(null) }
    val loadErrorText = stringResource(Res.string.download_profile_load_error)
    val startedText = stringResource(Res.string.downloads_season_started)
    val nothingToDownloadText = stringResource(Res.string.downloads_season_nothing)
    val alreadyRunningText = stringResource(Res.string.downloads_season_already_running)

    fun startDownload(confirmed: SeasonDownloadDefaults, owner: Int = profileId, keep: Boolean? = null) {
        val result = startBatch(
            SeasonBatchRequest(
                contentType = meta.type,
                parentMetaId = meta.id,
                parentMetaType = meta.type,
                title = meta.name,
                logo = meta.logo,
                poster = meta.poster,
                background = meta.background,
                seasonNumber = seasonNumber,
                episodes = meta.seasonBatchEpisodes(seasonNumber, CurrentDateProvider.todayIsoDate()),
                quality = confirmed.quality,
                maxBitrateMbps = confirmed.maxBitrateMbps,
                audioLanguage = confirmed.audioLanguage,
                sizePreference = confirmed.sizePreference,
            ),
        )
        if (keep != null) {
            if (keep) {
                autoDownloads.saveMix(
                    profileId = owner,
                    meta = meta,
                    mix = KeepDownloadingLatestReleased,
                    deleteAfterWatching = false,
                    shuffle = false,
                )
            } else {
                autoDownloads.declineKeepDownloading(owner, ruleKey)
            }
        }
        NuvioToastController.show(
            when (result) {
                SeasonBatchStart.Started -> startedText
                SeasonBatchStart.NothingToDownload -> nothingToDownloadText
                SeasonBatchStart.AlreadyRunning -> alreadyRunningText
            },
        )
    }
    val choiceScope = rememberCoroutineScope()
    var loadingChoices by remember { mutableStateOf(false) }

    Box(modifier = modifier) {
        // Drawn like the hero's "More actions" button so the two read as one group.
        Surface(
            modifier = Modifier.size(size),
            shape = CircleShape,
            color = if (menuOpen) {
                colorScheme.onBackground
            } else {
                backdropControlColor(colorScheme.surfaceVariant.copy(alpha = 0.82f))
            },
            contentColor = if (menuOpen) colorScheme.background else colorScheme.onSurface,
        ) {
            Box(
                modifier = Modifier
                    .size(size)
                    .nuvioFocusBorder(CircleShape)
                    .nuvioTooltip(tooltip)
                    .clickable(role = Role.Button) { menuOpen = true }
                    .semantics {
                        contentDescription = buttonName
                        stateDescription = buttonState
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (progress != null) {
                    val fraction = if (progress.total > 0) {
                        (progress.finished.toFloat() / progress.total).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    CircularProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxSize().padding(NuvioTokens.Space.s2),
                        color = tokens.colors.accent,
                        strokeWidth = 3.dp,
                        trackColor = colorScheme.onSurface.copy(alpha = 0.16f),
                    )
                }
                Icon(
                    imageVector = if (allDownloaded && progress == null) Icons.Rounded.Check else Icons.Rounded.Download,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
        if (autoDownloadRule != null) {
            // Sits over any state so the rule is visible while a season is added or after it is done.
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(tokens.colors.accent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Autorenew,
                    contentDescription = null,
                    tint = tokens.colors.onAccent,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        Menu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            MenuItem(
                text = seasonActionLabel,
                // With nothing released there is nothing to add, but stopping a run stays possible.
                enabled = progress != null || !noneReleased,
                modifier = Modifier.semantics {
                    role = Role.Button
                    contentDescription = seasonActionLabel
                },
                onClick = {
                    menuOpen = false
                    if (progress != null) {
                        cancelBatch(meta.id, seasonNumber)
                    } else {
                        keepNewEpisodes = false
                        if (!loadingChoices) {
                            loadingChoices = true
                            choiceScope.launch {
                                try {
                                    val choices = withContext(DownloadProfilesRepository.dispatcher) {
                                        SeasonDownloadChoices(profileId, kind = DownloadKind.Shows)
                                    }
                                    if (choices.settings.askEachTime || offerKeepDownloading) openChoices = choices
                                    else startDownload(choices.settings.defaultProfile(DownloadKind.Shows).choices)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    NuvioToastController.show(loadErrorText)
                                } finally {
                                    loadingChoices = false
                                }
                            }
                        }
                    }
                },
            )
            MenuItem(
                text = autoDownloadLabel,
                modifier = Modifier.semantics {
                    role = Role.Button
                    contentDescription = autoDownloadLabel
                },
                onClick = {
                    menuOpen = false
                    autoDownloadDialogProfileId = profileId
                },
            )
            MenuItem(
                text = keepShowLabel,
                modifier = Modifier.testTag(SeasonAlwaysKeepShowTag).semantics {
                    role = Role.Button
                    contentDescription = keepShowLabel
                },
                onClick = {
                    menuOpen = false
                    autoDownloads.setShowKept(profileId, ruleKey, !showKept)
                },
            )
        }
    }

    autoDownloadDialogProfileId?.let { dialogProfileId ->
        AutoDownloadDialog(
            meta = meta,
            rule = autoDownloadRule,
            profileId = dialogProfileId,
            controller = autoDownloads,
            onDismiss = { autoDownloadDialogProfileId = null },
        )
    }

    openChoices?.let { choices ->
        DownloadChoicesDialog(
            choices = choices,
            showProfiles = choices.settings.askEachTime,
            previewEpisode = meta.seasonBatchEpisodes(seasonNumber, CurrentDateProvider.todayIsoDate()).firstOrNull(),
            title = dialogTitle,
            message = stringResource(Res.string.downloads_season_dialog_message),
            confirmLabel = stringResource(Res.string.downloads_season_button),
            onDismiss = { openChoices = null },
            onConfirm = { confirmed ->
                val asked = offerKeepDownloading
                val keep = keepNewEpisodes
                val dialogProfileId = choices.profileId
                openChoices = null
                // Register the season before saving the rule so its first check waits for it.
                startDownload(confirmed, dialogProfileId, if (asked) keep else null)
            },
            content = {
                if (offerKeepDownloading) {
                    KeepDownloadingNewEpisodesOption(
                        selected = keepNewEpisodes,
                        onClick = { keepNewEpisodes = !keepNewEpisodes },
                    )
                }
            },
        )
    }
}

/**
 * The line under the Seasons strip for a show that has downloads but no rule, so new episodes can
 * be turned on without another season download. It stays with the strip because the hero row has
 * no room for a sentence.
 */
@Composable
internal fun SeasonNewEpisodesHint(
    meta: MetaDetails,
    modifier: Modifier = Modifier,
    profileId: Int = ProfileRepository.activeProfileId,
    autoDownloads: AutoDownloadController = AutoDownloads,
    /** The show's downloads. Null reads the app's download list. */
    showDownloads: StateFlow<List<DownloadItem>>? = null,
) {
    if (!seasonDownloadOffered(meta)) return
    val autoDownloadRules by autoDownloads.rules.collectAsState()
    val ruleKey = autoDownloadRuleKey(meta.type, meta.id)
    val hasRule = autoDownloadRules.any { it.key == ruleKey }
    val downloadItems = showDownloadItems(showDownloads)
    val show = shouldShowNewEpisodesHint(
        stillAiring = meta.isStillAiring(),
        hasDownloads = showHasDownloads(downloadItems, meta.id),
        hasRule = hasRule,
    )
    if (!show) return
    NewEpisodesNotAutomatic(
        modifier = modifier,
        onTurnOn = {
            autoDownloads.saveMix(
                profileId = profileId,
                meta = meta,
                mix = KeepDownloadingLatestReleased,
                deleteAfterWatching = false,
                shuffle = false,
            )
        },
    )
}

/** The hero's download button for [seasonNumber], or null where season downloads are not offered. */
internal fun seasonDownloadAction(meta: MetaDetails, seasonNumber: Int?): (@Composable (Dp) -> Unit)? {
    if (seasonNumber == null || !seasonDownloadOffered(meta)) return null
    return { size -> SeasonDownloadButton(meta = meta, seasonNumber = seasonNumber, size = size) }
}

/** Season downloads are offered for series on desktop while downloads are turned on. */
internal fun seasonDownloadOffered(meta: MetaDetails): Boolean =
    isDesktop && AppFeaturePolicy.downloadsEnabled && meta.type == "series"

/** "Season N", or "Specials" for season 0. */
@Composable
internal fun seasonDownloadLabel(seasonNumber: Int): String =
    if (seasonNumber <= 0) {
        stringResource(Res.string.episodes_specials)
    } else {
        stringResource(Res.string.episodes_season, seasonNumber)
    }

/** The given list, or the app's download list when none is given. */
@Composable
private fun showDownloadItems(showDownloads: StateFlow<List<DownloadItem>>?): List<DownloadItem> {
    val emptyDownloads = remember { MutableStateFlow(emptyList<DownloadItem>()) }
    val providedSnapshot by (showDownloads ?: emptyDownloads).collectAsState()
    val repositorySnapshot by DownloadsRepository.uiState.collectAsState()
    return if (showDownloads != null) providedSnapshot else repositorySnapshot.items
}

/**
 * True when the season has released episodes and each of them has a finished download. A queued,
 * paused or failed download does not count, so the check only appears once the files are there.
 */
internal fun seasonFullyDownloaded(
    items: List<DownloadItem>,
    parentMetaId: String,
    released: List<SeasonBatchEpisode>,
): Boolean {
    if (released.isEmpty()) return false
    val parent = parentMetaId.trim()
    if (parent.isEmpty()) return false
    val finished = items.asSequence()
        .filter { it.status == DownloadStatus.Completed && it.parentMetaId.trim() == parent }
        .mapNotNull { item ->
            val season = item.seasonNumber ?: return@mapNotNull null
            val episode = item.episodeNumber ?: return@mapNotNull null
            season to episode
        }
        .toSet()
    return released.all { (it.seasonNumber to it.episodeNumber) in finished }
}

/** The offer on the season-download step. Off unless the user turns it on. */
@Composable
private fun KeepDownloadingNewEpisodesOption(selected: Boolean, onClick: () -> Unit) {
    val label = stringResource(Res.string.downloads_season_keep_new)
    DialogOption(
        text = label,
        description = stringResource(Res.string.downloads_season_keep_new_description),
        selected = selected,
        role = Role.Checkbox,
        modifier = Modifier.semantics {
            contentDescription = label
            toggleableState = ToggleableState(selected)
        },
        onClick = onClick,
    )
}

@Composable
private fun NewEpisodesNotAutomatic(onTurnOn: () -> Unit, modifier: Modifier = Modifier) {
    val tokens = MaterialTheme.nuvio
    val turnOn = stringResource(Res.string.downloads_auto_turn_on)
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(Res.string.downloads_season_not_automatic),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = tokens.colors.textMuted,
        )
        TextButton(
            onClick = onTurnOn,
            modifier = Modifier.semantics { contentDescription = turnOn },
        ) {
            Text(text = turnOn, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/**
 * Lists profiles and rough sizes, with the existing controls under Advanced for a one-off choice.
 * Only confirmation saves a default or changes the ask switch.
 */
@Composable
internal fun DownloadChoicesDialog(
    choices: SeasonDownloadChoices,
    title: String,
    message: String,
    onConfirm: (SeasonDownloadDefaults) -> Unit,
    onDismiss: () -> Unit,
    confirmLabel: String = stringResource(Res.string.downloads_season_start),
    confirmEnabled: Boolean = true,
    showProfiles: Boolean = true,
    movie: Boolean = false,
    previewEpisode: com.nuvio.app.features.downloads.SeasonBatchEpisode? = null,
    content: @Composable ColumnScope.() -> Unit = {},
) {
    var picker by remember(choices) { mutableStateOf<DownloadPreferencePicker?>(null) }
    val scope = rememberCoroutineScope()
    var confirming by remember(choices) { mutableStateOf(false) }
    var saveError by remember(choices) { mutableStateOf(false) }
    var previewSizes by remember(choices) { mutableStateOf<Map<String, Long>>(emptyMap()) }
    LaunchedEffect(choices, previewEpisode) {
        val episode = previewEpisode ?: return@LaunchedEffect
        try {
            previewSizes = withContext(kotlinx.coroutines.Dispatchers.IO) {
                val streams = com.nuvio.app.features.details.MetaDetailsRepository.findEmbeddedStreams(episode.videoId)
                choices.profiles.mapNotNull { profile ->
                    val defaults = profile.choices
                    rankBatchCandidates(streams, defaults.quality, defaults.maxBitrateMbps, defaults.audioLanguage,
                        episode.runtimeMinutes, sizePreference = defaults.sizePreference, movie = movie)
                        .firstOrNull()?.announcedSizeBytes()?.let { profile.id to it }
                }.toMap()
            }
        } catch (error: CancellationException) { throw error } catch (_: Exception) { /* Rough sizes stay visible when sources cannot be checked. */ }
    }
    DialogSurface(
        onDismissRequest = { if (!confirming) onDismiss() },
        title = title,
        message = message,
    ) {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            if (!showProfiles) {
                Text(downloadProfileName(choices.settings.defaultProfile(choices.kind)))
            } else if (choices.advanced) {
                DownloadPreferenceRows(
                    quality = choices.quality,
                    maxBitrateMbps = choices.maxBitrateMbps,
                    audioLanguage = choices.audioLanguage,
                    onPick = { picker = it },
                    enabled = !confirming,
                )
                Text(stringResource(Res.string.download_profile_one_off), style = MaterialTheme.typography.bodySmall)
            } else {
                DownloadProfileRows(choices.profiles, choices.selectedId, choices::selectProfile,
                    previewEpisode?.runtimeMinutes, movie, previewSizes, enabled = !confirming)
                DialogOption(
                    text = stringResource(Res.string.download_profile_dont_ask),
                    selected = choices.dontAskAgain,
                    enabled = !confirming,
                    modifier = Modifier.semantics { toggleableState = ToggleableState(choices.dontAskAgain) },
                    role = Role.Checkbox,
                    onClick = { choices.dontAskAgain = !choices.dontAskAgain },
                )
            }
            if (showProfiles) TextButton(enabled = !confirming, onClick = {
                if (choices.advanced) choices.selectProfile(choices.selectedId) else choices.advanced = true
            }) {
                Text(stringResource(if (choices.advanced) Res.string.download_profiles_title else Res.string.download_profile_advanced))
            }
            if (saveError) Text(stringResource(Res.string.download_profile_save_error))
        }
        content()
        DialogButtons {
            DialogButton(
                text = stringResource(Res.string.action_cancel),
                onClick = onDismiss,
                enabled = !confirming,
            )
            DialogButton(
                text = confirmLabel,
                style = DialogButtonStyle.Primary,
                enabled = confirmEnabled && !confirming,
                onClick = {
                    confirming = true
                    scope.launch {
                        try {
                            val confirmed = withContext(DownloadProfilesRepository.dispatcher) { choices.confirm() }
                            onConfirm(confirmed)
                        } catch (error: CancellationException) { throw error } catch (_: Exception) { saveError = true } finally { confirming = false }
                    }
                },
            )
        }
    }

    DownloadPreferencePickers(
        picker = picker,
        quality = choices.quality,
        maxBitrateMbps = choices.maxBitrateMbps,
        audioLanguage = choices.audioLanguage,
        onQualityChange = { choices.quality = it },
        onMaxBitrateChange = { choices.maxBitrateMbps = it },
        onAudioLanguageChange = { choices.audioLanguage = it },
        onDismiss = { picker = null },
    )
}

/** The three download preferences. Each one has a row and, once picked, a picker. */
internal enum class DownloadPreferencePicker { Quality, MaxBitrate, AudioLanguage }

/**
 * The rows for quality, maximum bitrate and audio language, each showing its current value. A click
 * hands the row's [DownloadPreferencePicker] to [onPick]. Shared by the season download dialog, the
 * settings page and the first-start dialog, so that all of them offer the same choices.
 */
@Composable
internal fun DownloadPreferenceRows(
    quality: BatchQuality,
    maxBitrateMbps: Int?,
    audioLanguage: DebridStreamLanguage?,
    onPick: (DownloadPreferencePicker) -> Unit,
    /** Added to the audio language row's help, for a language that was taken from playback and is not saved yet. */
    audioLanguageNote: String? = null,
    enabled: Boolean = true,
) {
    val tokens = MaterialTheme.nuvio
    Column(verticalArrangement = Arrangement.spacedBy(tokens.spacing.controlGap)) {
        SeasonDownloadChoiceRow(
            enabled = enabled,
            title = stringResource(Res.string.downloads_season_quality_heading),
            value = batchQualityLabel(quality),
            onClick = { onPick(DownloadPreferencePicker.Quality) },
        )
        SeasonDownloadChoiceRow(
            enabled = enabled,
            title = stringResource(Res.string.downloads_season_max_bitrate),
            description = stringResource(Res.string.downloads_season_max_bitrate_description),
            value = maxBitrateLabel(maxBitrateMbps),
            onClick = { onPick(DownloadPreferencePicker.MaxBitrate) },
        )
        SeasonDownloadChoiceRow(
            enabled = enabled,
            title = stringResource(Res.string.downloads_season_audio_language),
            description = listOfNotNull(
                stringResource(Res.string.downloads_season_audio_language_description),
                audioLanguageNote,
            ).joinToString(" "),
            value = audioLanguageLabel(audioLanguage),
            onClick = { onPick(DownloadPreferencePicker.AudioLanguage) },
        )
    }
}

/** The picker for [picker], if there is one. A choice is handed to its callback and closes the picker. */
@Composable
internal fun DownloadPreferencePickers(
    picker: DownloadPreferencePicker?,
    quality: BatchQuality,
    maxBitrateMbps: Int?,
    audioLanguage: DebridStreamLanguage?,
    onQualityChange: (BatchQuality) -> Unit,
    onMaxBitrateChange: (Int?) -> Unit,
    onAudioLanguageChange: (DebridStreamLanguage?) -> Unit,
    onDismiss: () -> Unit,
) {
    when (picker) {
        DownloadPreferencePicker.Quality -> DownloadChoiceDialog(
            title = stringResource(Res.string.downloads_season_quality_heading),
            options = BatchQuality.entries,
            selected = quality,
            label = { batchQualityLabel(it) },
            onSelect = {
                onQualityChange(it)
                onDismiss()
            },
            onDismiss = onDismiss,
        )
        DownloadPreferencePicker.MaxBitrate -> DownloadChoiceDialog(
            title = stringResource(Res.string.downloads_season_max_bitrate),
            options = SeasonDownloadDefaults.maxBitrateOptions,
            selected = maxBitrateMbps,
            label = { maxBitrateLabel(it) },
            onSelect = {
                onMaxBitrateChange(it)
                onDismiss()
            },
            onDismiss = onDismiss,
        )
        DownloadPreferencePicker.AudioLanguage -> {
            val options = SeasonDownloadDefaults.audioLanguageOptions.map { language ->
                LanguageSelectionOption(value = language?.code, label = audioLanguageLabel(language))
            }
            LanguageSelectionDialog(
                title = stringResource(Res.string.downloads_season_audio_language),
                options = options,
                selectedValue = audioLanguage?.code,
                onSelect = { code ->
                    onAudioLanguageChange(SeasonDownloadDefaults.audioLanguageOptions.firstOrNull { it?.code == code })
                    onDismiss()
                },
                onDismiss = onDismiss,
            )
        }
        null -> Unit
    }
}

/**
 * The three preferences with their pickers, for a page that edits them in place: every choice is
 * handed to its callback as soon as it is made.
 */
@Composable
internal fun DownloadPreferenceEditor(
    quality: BatchQuality,
    maxBitrateMbps: Int?,
    audioLanguage: DebridStreamLanguage?,
    onQualityChange: (BatchQuality) -> Unit,
    onMaxBitrateChange: (Int?) -> Unit,
    onAudioLanguageChange: (DebridStreamLanguage?) -> Unit,
    audioLanguageNote: String? = null,
    enabled: Boolean = true,
) {
    var picker by remember { mutableStateOf<DownloadPreferencePicker?>(null) }
    DownloadPreferenceRows(quality, maxBitrateMbps, audioLanguage, onPick = { picker = it }, audioLanguageNote = audioLanguageNote, enabled = enabled)
    DownloadPreferencePickers(
        picker = picker,
        quality = quality,
        maxBitrateMbps = maxBitrateMbps,
        audioLanguage = audioLanguage,
        onQualityChange = onQualityChange,
        onMaxBitrateChange = onMaxBitrateChange,
        onAudioLanguageChange = onAudioLanguageChange,
        onDismiss = { picker = null },
    )
}

/**
 * A picker for one download choice. Every option is a radio button of one group that is named by
 * its label, so assistive technology reads the option and whether it is the chosen one.
 */
@Composable
internal fun <T> DownloadChoiceDialog(
    title: String,
    options: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    DialogSurface(onDismissRequest = onDismiss, title = title) {
        Column(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(tokens.spacing.controlGap),
        ) {
            options.forEach { option ->
                val optionLabel = label(option)
                DialogOption(
                    text = optionLabel,
                    modifier = Modifier.semantics { contentDescription = optionLabel },
                    selected = option == selected,
                    onClick = { onSelect(option) },
                )
            }
        }
        DialogButtons {
            DialogButton(text = stringResource(Res.string.action_done), onClick = onDismiss)
        }
    }
}

/**
 * One download choice: a button named by [title] whose state is the current [value]. A click opens
 * its picker.
 */
@Composable
internal fun SeasonDownloadChoiceRow(
    title: String,
    value: String,
    onClick: () -> Unit,
    description: String? = null,
    enabled: Boolean = true,
) {
    val tokens = MaterialTheme.nuvio
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(tokens.shapes.compactCard)
            .background(tokens.colors.textPrimary.copy(alpha = tokens.opacity.subtle))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = title
                stateDescription = value
            }
            .padding(horizontal = NuvioTokens.Space.s14, vertical = NuvioTokens.Space.s12),
        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s2),
        ) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge, color = tokens.colors.textPrimary)
            if (description != null) {
                Text(text = description, style = MaterialTheme.typography.bodySmall, color = tokens.colors.textMuted)
            }
        }
        Text(text = value, style = MaterialTheme.typography.bodyMedium, color = tokens.colors.textSecondary)
    }
}

@Composable
internal fun batchQualityLabel(quality: BatchQuality): String = when (quality) {
    BatchQuality.BestAvailable -> stringResource(Res.string.downloads_season_quality_any)
    BatchQuality.P2160 -> stringResource(Res.string.downloads_season_quality_2160)
    BatchQuality.P1080 -> stringResource(Res.string.downloads_season_quality_1080)
    BatchQuality.P720 -> stringResource(Res.string.downloads_season_quality_720)
    BatchQuality.P480 -> stringResource(Res.string.downloads_season_quality_480)
}

@Composable
internal fun maxBitrateLabel(maxBitrateMbps: Int?): String =
    if (maxBitrateMbps == null) {
        stringResource(Res.string.downloads_season_bitrate_no_limit)
    } else {
        stringResource(Res.string.downloads_season_bitrate_value, maxBitrateMbps)
    }

@Composable
internal fun audioLanguageLabel(language: DebridStreamLanguage?): String =
    language?.label ?: stringResource(Res.string.downloads_season_audio_language_any)
