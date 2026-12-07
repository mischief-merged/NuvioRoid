package com.nuvio.app.features.updater

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import com.nuvio.app.core.ui.NuvioTheme
import org.junit.Rule
import kotlin.test.Test
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.updates_quarantine_hint
import org.jetbrains.compose.resources.getString
import kotlin.test.assertEquals

class UpdaterDetailsSigningTest {
    @get:Rule val compose = createComposeRule()
    private fun check(kind: String?, expected: Int) {
        val update = AppUpdate("1.1.40.1", "Update", "Notes", null, "update.dmg", "https://updates.example/update.dmg", 3)
        compose.setContent {
            NuvioTheme { UpdateDetailsSheet(AppUpdaterUiState(runningSignatureKind = kind), update, {}, {}) }
        }
        assertEquals(expected, compose.onAllNodesWithText(runBlocking { getString(Res.string.updates_quarantine_hint) }).fetchSemanticsNodes().size)
    }
    @Test fun `certificate signed build has no unsigned hint`() = check("signed", 0)
    @Test fun `unknown signature has no unsigned hint`() = check(null, 0)
    @Test fun `unsigned build shows unsigned hint`() = check("unsigned", 1)
    @Test fun `ad hoc build shows unsigned hint`() = check("adhoc", 1)
}
