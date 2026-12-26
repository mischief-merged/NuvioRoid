package com.nuvio.app.core.ui

import androidx.compose.ui.Modifier

internal actual fun Modifier.nuvioTooltip(
    label: String,
    spatialFocus: Boolean,
    accessibilityName: Boolean,
): Modifier = this
