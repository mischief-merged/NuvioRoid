package com.nuvio.app.features.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import com.nuvio.app.features.downloads.DownloadNotificationPreferences
import com.nuvio.app.features.player.desktop.DesktopHostOs
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal actual fun DownloadNotificationSetting(isTablet: Boolean) {
    if (DesktopHostOs.current != DesktopHostOs.MACOS) return
    val enabled by DownloadNotificationPreferences.enabled.collectAsState()
    val ready by DownloadNotificationPreferences.ready.collectAsState()
    val authorization by DownloadNotificationPreferences.authorization.collectAsState()
    val scope = rememberCoroutineScope()
    SettingsSwitchRow(
        title = stringResource(Res.string.download_notification_setting),
        description = stringResource(when (authorization) {
            1 -> Res.string.download_notification_permission_blocked
            3 -> Res.string.download_notification_unavailable
            else -> Res.string.download_notification_description
        }),
        checked = enabled, enabled = ready, isTablet = isTablet,
        onCheckedChange = { scope.launch { runCatching { DownloadNotificationPreferences.setEnabled(it) } } },
    )
}
