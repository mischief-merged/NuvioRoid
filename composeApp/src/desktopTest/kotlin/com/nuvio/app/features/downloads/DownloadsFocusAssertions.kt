package com.nuvio.app.features.downloads

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.navigation.assertSharedRing

@OptIn(ExperimentalTestApi::class)
internal fun SemanticsNodeInteraction.assertDownloadsFocusRing(): SemanticsNodeInteraction {
    ControllerManager.notifyNavigationInput()
    requestFocus()
    assertSharedRing()
    return this
}

@OptIn(ExperimentalTestApi::class)
internal fun SemanticsNodeInteraction.activateWithDownloadsRing() {
    try {
        assertDownloadsFocusRing().performKeyInput { pressKey(Key.Enter) }
    } finally {
        ControllerManager.forceDeactivateController()
    }
}
