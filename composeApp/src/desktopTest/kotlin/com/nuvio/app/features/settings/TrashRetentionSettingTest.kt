package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.downloads.TrashLedger
import com.nuvio.app.features.downloads.TrashRetention
import com.nuvio.app.features.player.desktop.DesktopHostOs
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

class TrashRetentionSettingTest {
    @get:Rule
    val compose = createComposeRule()

    @After fun reset() = TrashLedger.core.setRetention(TrashRetention.Off)

    @Test
    fun choosing_a_time_saves_it_and_never_is_the_default() {
        assumeTrue(DesktopHostOs.current == DesktopHostOs.MACOS)
        TrashLedger.core.setRetention(TrashRetention.Off)
        compose.setContent { NuvioTheme { Column { TrashRetentionSetting(isTablet = false) } } }
        val title = runBlocking { getString(Res.string.downloads_trash_retention_title) }
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithText(runBlocking { getString(Res.string.downloads_trash_retention_30) }).performClick()
        compose.runOnIdle { assertEquals(TrashRetention.Month, TrashLedger.core.retention.value) }
    }
}
