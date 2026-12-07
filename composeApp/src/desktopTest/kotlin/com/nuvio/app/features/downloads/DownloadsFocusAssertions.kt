package com.nuvio.app.features.downloads

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.navigation.assertSharedRing

@OptIn(ExperimentalTestApi::class)
internal fun SemanticsNodeInteraction.assertDownloadsFocusRing(): SemanticsNodeInteraction {
    ControllerManager.notifyNavigationInput()
    // Key input is delivered to the current focus owner, even when invoked on the target node.
    for (step in 0 until 200) {
        if (fetchSemanticsNode().config.getOrElse(SemanticsProperties.Focused) { false }) break
        performKeyInput { pressKey(Key.Tab) }
    }
    check(fetchSemanticsNode().config.getOrElse(SemanticsProperties.Focused) { false }) {
        "The control could not be reached with Tab"
    }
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
