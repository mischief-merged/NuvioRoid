package com.nuvio.app.features.settings

import androidx.compose.runtime.Composable

/** How long downloads the app moved to the Trash stay there (desktop only). */
@Composable
internal expect fun TrashRetentionSetting(isTablet: Boolean)
