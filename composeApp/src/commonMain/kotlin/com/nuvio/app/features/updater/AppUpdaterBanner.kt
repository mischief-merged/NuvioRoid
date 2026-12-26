package com.nuvio.app.features.updater

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.build.AppFeaturePolicy
import com.nuvio.app.core.ui.AppTheme
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.core.ui.accentBrush
import com.nuvio.app.core.ui.appTheme
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.themePalette
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.updates_transfer_cancelled
import nuvio.composeapp.generated.resources.action_close
import nuvio.composeapp.generated.resources.action_continue
import nuvio.composeapp.generated.resources.action_install
import nuvio.composeapp.generated.resources.action_later
import nuvio.composeapp.generated.resources.action_retry
import nuvio.composeapp.generated.resources.action_update
import nuvio.composeapp.generated.resources.updates_action_restart_to_update
import nuvio.composeapp.generated.resources.updates_action_download
import nuvio.composeapp.generated.resources.updates_action_cancel_download
import nuvio.composeapp.generated.resources.updates_debug_test_complete
import nuvio.composeapp.generated.resources.updates_details_channel_label
import nuvio.composeapp.generated.resources.updates_details_size_label
import nuvio.composeapp.generated.resources.updates_details_title
import nuvio.composeapp.generated.resources.updates_details_version_range
import nuvio.composeapp.generated.resources.updates_downloading_progress
import nuvio.composeapp.generated.resources.updates_installing
import nuvio.composeapp.generated.resources.updates_message_allow_installs
import nuvio.composeapp.generated.resources.updates_message_ready
import nuvio.composeapp.generated.resources.updates_no_release_notes
import nuvio.composeapp.generated.resources.updates_preparing_download
import nuvio.composeapp.generated.resources.updates_quarantine_hint
import nuvio.composeapp.generated.resources.updates_ready_to_restart
import nuvio.composeapp.generated.resources.updates_release_notes
import nuvio.composeapp.generated.resources.updates_release_notes_version_header
import nuvio.composeapp.generated.resources.updates_title_allow_installs
import nuvio.composeapp.generated.resources.updates_title_available
import nuvio.composeapp.generated.resources.updates_verifying_download
import nuvio.composeapp.generated.resources.updates_waiting_for_downloads
import nuvio.composeapp.generated.resources.updates_waiting_for_playback
import nuvio.composeapp.generated.resources.updates_waiting_for_playback_and_downloads
import nuvio.composeapp.generated.resources.updates_whats_new_dismiss
import nuvio.composeapp.generated.resources.updates_whats_new_subtitle
import nuvio.composeapp.generated.resources.updates_whats_new_title
import org.jetbrains.compose.resources.stringResource
import com.nuvio.app.core.ui.nuvioTooltip

@Composable
fun AppUpdaterHost(
    controller: AppUpdaterController,
    modifier: Modifier = Modifier,
    canShowWhatsNew: Boolean = true,
    content: @Composable () -> Unit,
) {
    if (!controller.updaterEnabled || !AppUpdaterPlatform.isSupported) {
        content()
        return
    }

    val state by controller.uiState.collectAsStateWithLifecycle()
    var showUpdateDetails by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(controller) {
        controller.ensureAutoCheckStarted()
    }
    LaunchedEffect(state.update?.tag) {
        showUpdateDetails = false
    }

    val update = state.update
    val showBanner = state.showDialog && update != null

    Column(modifier = modifier) {
        AnimatedVisibility(
            visible = showBanner,
            enter = expandVertically(
                expandFrom = Alignment.Top,
                animationSpec = tween(durationMillis = 300),
            ) + fadeIn(animationSpec = tween(durationMillis = 180)),
            exit = shrinkVertically(
                shrinkTowards = Alignment.Top,
                animationSpec = tween(durationMillis = 240),
            ) + fadeOut(animationSpec = tween(durationMillis = 150)),
        ) {
            update?.let { availableUpdate ->
                AppUpdateBanner(
                    state = state,
                    update = availableUpdate,
                    onDownload = { if (AppUpdaterPlatform.usesForkUpdateFeed) showUpdateDetails = true else controller.downloadUpdate() },
                    onInstall = { if (AppUpdaterPlatform.usesForkUpdateFeed) showUpdateDetails = true else controller.installDownloadedUpdate() },
                    onShowUpdateDetails = { showUpdateDetails = true },
                    onDismiss = controller::dismissDialog,
                    onCancelDownload = controller::cancelDownload,
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .then(
                    if (showBanner) {
                        Modifier.consumeWindowInsets(WindowInsets.statusBars)
                    } else {
                        Modifier
                    },
                ),
        ) {
            content()
        }
    }

    if (showUpdateDetails && update != null) {
        if (AppUpdaterPlatform.usesForkUpdateFeed) {
            UpdateDetailsSheet(
                state = state,
                update = update,
                onUpdate = if (state.downloadedUpdatePath != null) {
                    controller::installDownloadedUpdate
                } else {
                    controller::downloadUpdate
                },
                onDismiss = { showUpdateDetails = false; controller.dismissUpdateDetails() },
                onCancelDownload = controller::cancelDownload,
            )
        } else {
            LegacyReleaseNotesDialog(
                update = update,
                onDismiss = { showUpdateDetails = false; controller.dismissUpdateDetails() },
            )
        }
    }

    if (AppUpdaterPlatform.usesForkUpdateFeed && canShowWhatsNew && state.showWhatsNew) {
        WhatsNewSheet(
            versionDisplay = state.currentVersionDisplay,
            entries = state.whatsNewEntries,
            onDismiss = controller::dismissWhatsNew,
        )
    }

    if (state.showInstallPermissionDialog) {
        UnknownSourcesDialog(
            onContinue = controller::resumeInstallation,
            onDismiss = controller::dismissDialog,
        )
    }
}

@Composable
internal fun AppUpdateBanner(
    state: AppUpdaterUiState,
    update: AppUpdate,
    onDownload: () -> Unit,
    onInstall: () -> Unit,
    onShowUpdateDetails: () -> Unit,
    onDismiss: () -> Unit,
    onCancelDownload: () -> Unit = {},
) {
    val detailsLabel = stringResource(Res.string.updates_details_title)
    val dismissLabel = stringResource(Res.string.action_close)
    val cancelLabel = stringResource(Res.string.updates_action_cancel_download)
    val primaryLabel = stringResource(when {
        AppUpdaterPlatform.usesForkUpdateFeed && state.downloadedUpdatePath == null -> Res.string.updates_action_download
        AppUpdaterPlatform.usesForkUpdateFeed -> Res.string.updates_action_restart_to_update
        state.errorMessage != null -> Res.string.action_retry
        state.downloadedUpdatePath != null -> Res.string.action_install
        else -> Res.string.action_update
    })
    val tokens = MaterialTheme.nuvio
    val usesForkFeed = AppUpdaterPlatform.usesForkUpdateFeed
    val busy = state.isBusy
    val targetProgress = when {
        state.isDownloading -> state.downloadProgress ?: 0f
        state.isVerifying || state.isInstalling -> 1f
        state.isDebugTest && !state.isUpdateAvailable -> 1f
        else -> 0f
    }.coerceIn(0f, 1f)
    val progress by animateFloatAsState(
        targetValue = targetProgress,
        animationSpec = tween(durationMillis = 180),
        label = "updateBannerProgress",
    )
    val containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val isWhiteTheme = MaterialTheme.appTheme == AppTheme.WHITE
    val progressBrush = MaterialTheme.themePalette.accentBrush()
    val progressAlpha = if (isWhiteTheme) 0.18f else 1f
    val dividerColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)
    val debugTestComplete = state.isDebugTest && !state.isDownloading && !state.isUpdateAvailable

    val notesSnippet = if (usesForkFeed) {
        ReleaseNotesParser.formatBannerSummary(state.pendingUpdateNotes)
            ?: ReleaseNotesParser.parse(update.notes).headline
    } else {
        update.notes
            .lineSequence()
            .map { it.trim().removePrefix("-").removePrefix("*").trim() }
            .firstOrNull { it.isNotEmpty() }
    }
    val showingNotesSummary = usesForkFeed &&
        notesSnippet != null &&
        state.errorMessage == null &&
        !busy &&
        !debugTestComplete &&
        state.deferredInstallReason == null &&
        state.downloadedUpdatePath == null

    val subtitle = when {
        state.errorMessage != null -> state.errorMessage
        state.isInstalling -> stringResource(Res.string.updates_installing)
        state.isVerifying -> stringResource(Res.string.updates_verifying_download)
        state.isDownloading && state.downloadProgress != null -> stringResource(
            Res.string.updates_downloading_progress,
            (state.downloadProgress * 100).toInt().coerceIn(0, 100),
        )
        state.isDownloading -> stringResource(Res.string.updates_preparing_download)
        state.downloadCancelled -> stringResource(Res.string.updates_transfer_cancelled)
        debugTestComplete -> stringResource(Res.string.updates_debug_test_complete)
        state.deferredInstallReason != null -> deferredInstallMessage(state.deferredInstallReason).orEmpty()
        state.downloadedUpdatePath != null && usesForkFeed ->
            stringResource(Res.string.updates_ready_to_restart)
        state.downloadedUpdatePath != null -> stringResource(Res.string.updates_message_ready)
        notesSnippet != null -> notesSnippet
        else -> stringResource(Res.string.updates_title_available)
    }

    val channelShortLabel = if (usesForkFeed) formatFeedChannelShortLabel(state.feedInfo) else null
    val versionLabel = if (usesForkFeed) {
        stringResource(Res.string.updates_release_notes_version_header, update.versionDisplay)
    } else {
        update.tag
    }
    val updateLabel = listOfNotNull(
        versionLabel,
        update.assetSizeBytes?.let(::formatFileSize),
        channelShortLabel,
    ).joinToString(separator = " • ")

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                drawRect(containerColor)
                if (progress > 0f) {
                    drawRect(
                        brush = progressBrush,
                        alpha = progressAlpha,
                        size = Size(width = size.width * progress, height = size.height),
                    )
                }
                drawRect(
                    color = dividerColor,
                    topLeft = Offset(0f, size.height - 1.dp.toPx()),
                    size = Size(width = size.width, height = 1.dp.toPx()),
                )
            }
            .windowInsetsPadding(WindowInsets.statusBars),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 68.dp)
                .padding(horizontal = tokens.spacing.screenHorizontal, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (debugTestComplete) Icons.Rounded.CheckCircle else Icons.Rounded.CloudDownload,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(24.dp),
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = updateLabel,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        state.errorMessage != null -> MaterialTheme.colorScheme.error
                        busy && isWhiteTheme -> MaterialTheme.colorScheme.onSurface
                        busy -> MaterialTheme.colorScheme.onPrimary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = if (showingNotesSummary && state.pendingUpdateNotes.size > 1) 4 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (usesForkFeed) {
                TextButton(
                    onClick = onShowUpdateDetails,
                    modifier = Modifier.updateActionName(detailsLabel),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Info,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(Res.string.updates_details_title))
                }
            } else {
                IconButton(
                    onClick = onShowUpdateDetails,
                    enabled = update.notes.isNotBlank(),
                    modifier = Modifier.size(40.dp).nuvioTooltip(stringResource(Res.string.updates_release_notes)),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Info,
                        contentDescription = stringResource(Res.string.updates_release_notes),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }

            if (state.isDownloading || state.isVerifying) {
                TextButton(onClick = onCancelDownload, modifier = Modifier.updateActionName(cancelLabel)) {
                    Text(stringResource(Res.string.updates_action_cancel_download))
                }
            }
            if (!busy && !debugTestComplete) {
                Button(
                    onClick = if (state.downloadedUpdatePath != null) onInstall else onDownload,
                    enabled = state.downloadedUpdatePath != null || state.isUpdateAvailable,
                    modifier = Modifier.heightIn(min = 40.dp).updateActionName(primaryLabel),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(primaryLabel)
                }
            }

            if (!busy) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(40.dp).updateActionName(dismissLabel).nuvioTooltip(stringResource(Res.string.action_close)),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UpdateDetailsSheet(
    state: AppUpdaterUiState,
    update: AppUpdate,
    onUpdate: () -> Unit,
    onDismiss: () -> Unit,
    onCancelDownload: () -> Unit = {},
) {
    val dismissLabel = stringResource(Res.string.action_close)
    val primaryLabel = stringResource(if (state.downloadedUpdatePath == null) Res.string.updates_action_download else Res.string.updates_action_restart_to_update)
    val cancelLabel = stringResource(Res.string.updates_action_cancel_download)
    val channelLabel = formatFeedChannelLabel(state.feedInfo)
    val sizeLabel = update.assetSizeBytes?.let(::formatFileSize)
    val busy = state.isBusy
    val entries = state.pendingUpdateNotes.ifEmpty {
        val version = NuvioRoidVersion.parse(update.versionDisplay, explicitBuild = update.buildNumber)
            ?: NuvioRoidVersion.parse(update.tag)
            ?: NuvioRoidVersion.fromForkIdentity()
        listOf(
            ReleaseNoteEntry(
                version = version,
                versionDisplay = update.versionDisplay.ifBlank { version.format() },
                tag = update.tag,
                title = update.title,
                notes = update.notes,
                releaseUrl = update.releaseUrl,
            ),
        )
    }

    DialogSurface(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(max = 560.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(Res.string.updates_details_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(
                        Res.string.updates_details_version_range,
                        state.currentVersionDisplay,
                        update.versionDisplay,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

        }

        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(Res.string.updates_details_channel_label, channelLabel),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (sizeLabel != null) {
                Text(
                    text = stringResource(Res.string.updates_details_size_label, sizeLabel),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        if (busy) {
            Text(
                text = when {
                    state.isInstalling -> stringResource(Res.string.updates_installing)
                    state.isVerifying -> stringResource(Res.string.updates_verifying_download)
                    state.downloadProgress != null -> stringResource(Res.string.updates_downloading_progress, (state.downloadProgress * 100).toInt())
                    else -> stringResource(Res.string.updates_preparing_download)
                },
            )
            val progress = state.downloadProgress
            if (state.isDownloading && progress != null) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
        }
        if (state.downloadCancelled) Text(stringResource(Res.string.updates_transfer_cancelled))
        deferredInstallMessage(state.deferredInstallReason)?.let { Text(it) }
        state.errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ReleaseNotesVersionList(entries = entries)
            if (state.runningSignatureKind in setOf("unsigned", "adhoc")) {
                Text(
                    text = stringResource(Res.string.updates_quarantine_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        DialogButtons {
            if (state.isDownloading || state.isVerifying) {
                DialogButton(
                    text = cancelLabel,
                    modifier = Modifier.updateActionName(cancelLabel),
                    onClick = onCancelDownload,
                )
            }
            if (!busy && !state.isDebugTest) {
                DialogButton(
                    text = primaryLabel,
                    modifier = Modifier.updateActionName(primaryLabel),
                    onClick = onUpdate,
                    style = DialogButtonStyle.Primary,
                )
            }
            DialogButton(text = dismissLabel, onClick = onDismiss, modifier = Modifier.updateActionName(dismissLabel))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WhatsNewSheet(
    versionDisplay: String,
    entries: List<ReleaseNoteEntry>,
    onDismiss: () -> Unit,
) {
    val closeLabel = stringResource(Res.string.action_close)
    val dismissLabel = stringResource(Res.string.updates_whats_new_dismiss)
    DialogSurface(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(max = 560.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(Res.string.updates_whats_new_title, versionDisplay),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(Res.string.updates_whats_new_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onDismiss, modifier = Modifier.updateActionName(closeLabel)) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ReleaseNotesVersionList(
                entries = entries,
                showSingleHeader = entries.size > 1,
            )
        }

        DialogButtons {
            DialogButton(
                text = dismissLabel,
                modifier = Modifier.updateActionName(dismissLabel),
                onClick = onDismiss,
                style = DialogButtonStyle.Primary,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LegacyReleaseNotesDialog(
    update: AppUpdate,
    onDismiss: () -> Unit,
) {
    DialogSurface(
        onDismissRequest = onDismiss,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(Res.string.updates_release_notes),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = update.title,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(modifier = Modifier.nuvioTooltip(stringResource(Res.string.action_close)), onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(Res.string.action_close),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = update.notes.ifBlank { stringResource(Res.string.updates_no_release_notes) },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UnknownSourcesDialog(
    onContinue: () -> Unit,
    onDismiss: () -> Unit,
) {
    DialogSurface(
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.updates_title_allow_installs),
    ) {
        Text(
            text = stringResource(Res.string.updates_message_allow_installs),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DialogButtons {
            DialogButton(
                text = stringResource(Res.string.action_later),
                onClick = onDismiss,
            )
            DialogButton(
                text = stringResource(Res.string.action_continue),
                onClick = onContinue,
                style = DialogButtonStyle.Primary,
            )
        }
    }
}

private fun Modifier.updateActionName(label: String): Modifier = semantics {
    contentDescription = label
    role = Role.Button
}

@Composable
private fun deferredInstallMessage(reason: InstallBlockReason?): String? = when (reason) {
    InstallBlockReason.VIDEO_AND_DOWNLOAD -> stringResource(Res.string.updates_waiting_for_playback_and_downloads)
    InstallBlockReason.VIDEO_PLAYING -> stringResource(Res.string.updates_waiting_for_playback)
    InstallBlockReason.DOWNLOAD_ACTIVE -> stringResource(Res.string.updates_waiting_for_downloads)
    null -> null
}
