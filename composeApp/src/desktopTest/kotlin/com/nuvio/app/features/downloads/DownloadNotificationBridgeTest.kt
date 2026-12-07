package com.nuvio.app.features.downloads

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.player.desktop.DesktopHostOs
import com.nuvio.app.features.player.desktop.NativePlayerBridge
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DownloadNotificationBridgeTest {
    @Test fun wordingMatchesTheDownloadsSettings() = runTest {
        assertEquals("Show a notification when downloads are held or a season finishes.",
            getString(Res.string.download_notification_description))
        assertEquals("Downloads are held" to
            "Downloads are paused on a hotspot. They will continue on a regular connection.",
            downloadNotificationText(DownloadNotice.Held(DownloadHoldReason.Hotspot)))
    }

    @Test fun unbundledNativeBridgeDoesNotAskOrPost() {
        if (DesktopHostOs.current != DesktopHostOs.MACOS) return
        NativePlayerBridge.ensureLoaded()
        var opened = false
        val listener = object : MacDownloadNotificationListener {
            override fun canPresent(identifier: String): Boolean = false
            override fun openDownloads() { opened = true }
        }
        assertFalse(MacDownloadNotifications.install(listener))
        MacDownloadNotifications.refreshAuthorization()
        assertEquals(3, MacDownloadNotifications.authorization())
        assertFalse(MacDownloadNotifications.requestAuthorization("download-test"))
        assertFalse(MacDownloadNotifications.authorizationRequestPending())
        MacDownloadNotifications.post("download-test", "Downloads", "")
        MacDownloadNotifications.uninstall()
        assertFalse(opened)
    }

    @Test fun realStoreRetainsHistoryAndKeepsProfilesSeparate() {
        val root = Files.createTempDirectory("download-notifications")
        DesktopStorage.setRootDirForTest(root)
        try {
            val store = DownloadNotificationStore()
            val state = DownloadNotificationState(held = setOf(DownloadHoldReason.Hotspot), finishedRuns = setOf("run"))
            store.save(1, state)
            DesktopStorage.resetInMemoryStores()
            assertEquals(state, DownloadNotificationStore().load(1))
            assertEquals(DownloadNotificationState(), DownloadNotificationStore().load(2))
        } finally {
            DesktopStorage.setRootDirForTest(null)
        }
    }
}
