package com.nuvio.app.features.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.nuvio.app.core.ui.Chip
import com.nuvio.app.features.downloads.TrashLedger
import com.nuvio.app.features.downloads.TrashRetention
import com.nuvio.app.features.player.desktop.DesktopHostOs
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal actual fun TrashRetentionSetting(isTablet: Boolean) {
    // Only the Mac reports where a trashed file lands, so only there can the app empty its own.
    if (DesktopHostOs.current != DesktopHostOs.MACOS) return
    val retention by TrashLedger.core.retention.collectAsState()
    SettingsGroup(isTablet = isTablet) {
        SettingsChipRow(
            title = stringResource(Res.string.downloads_trash_retention_title),
            description = stringResource(Res.string.downloads_trash_retention_description),
            isTablet = isTablet,
            footer = stringResource(Res.string.downloads_trash_retention_footer),
        ) {
            TrashRetention.entries.forEach { option ->
                Chip(
                    label = stringResource(
                        when (option) {
                            TrashRetention.Off -> Res.string.downloads_trash_retention_off
                            TrashRetention.Week -> Res.string.downloads_trash_retention_7
                            TrashRetention.Month -> Res.string.downloads_trash_retention_30
                            TrashRetention.Quarter -> Res.string.downloads_trash_retention_90
                        },
                    ),
                    selected = retention == option,
                    onClick = { TrashLedger.core.setRetention(option) },
                )
            }
        }
    }
}
