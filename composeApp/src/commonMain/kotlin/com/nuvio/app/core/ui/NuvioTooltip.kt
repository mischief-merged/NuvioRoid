package com.nuvio.app.core.ui

import androidx.compose.ui.Modifier

/** Shows the desktop label without changing layout or taking focus. */
internal expect fun Modifier.nuvioTooltip(
    label: String,
    spatialFocus: Boolean = false,
    accessibilityName: Boolean = false,
): Modifier
