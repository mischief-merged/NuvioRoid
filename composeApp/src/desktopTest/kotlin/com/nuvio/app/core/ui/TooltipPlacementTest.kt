package com.nuvio.app.core.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.nuvio.app.controller.KeyboardFocus
import org.junit.After
import org.junit.Rule
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A header with a back arrow and a title, as on the Settings pages. */
class TooltipPlacementTest {
    @get:Rule val compose = createComposeRule()
    @After fun clearFocus() { KeyboardFocus.disarm() }

    private fun header(withLayer: Boolean) = compose.setContent {
        val row = @androidx.compose.runtime.Composable {
            Row(Modifier.fillMaxWidth().padding(start = 40.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                IconButton(onClick = {}, modifier = Modifier.testTag("back").nuvioTooltip("Back")) { Text("<") }
                Text("Downloads", Modifier.testTag("title"))
            }
        }
        if (withLayer) ProvideTooltipHost { row() } else row()
    }

    private fun check(withLayer: Boolean) {
        header(withLayer)
        val titleBefore = compose.onNodeWithTag("title").getUnclippedBoundsInRoot().left
        compose.onNodeWithTag("back").performMouseInput { enter(center) }
        compose.waitUntil(3_000) { compose.onAllNodesWithText("Back").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        // Showing the label must not move anything beside the control.
        assertEquals(titleBefore, compose.onNodeWithTag("title").getUnclippedBoundsInRoot().left)
        // The label sits under the control, not centred on the row.
        val back = compose.onNodeWithTag("back").fetchSemanticsNode().boundsInWindow
        val label = compose.onNodeWithText("Back").fetchSemanticsNode().boundsInWindow
        assertTrue(abs(label.center.x - back.center.x) < 2f, "label at ${label.center.x}, control at ${back.center.x}")
        assertTrue(label.top >= back.bottom, "label top ${label.top} is above the control bottom ${back.bottom}")
    }

    @Test fun the_label_sits_under_its_control_and_nothing_beside_it_moves() = check(withLayer = true)
}
