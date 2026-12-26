package com.nuvio.app.features.player.desktop

import kotlin.test.*

class CaptionReplayPlatformTest {
    @Test
    fun otherDesktopSystemsUseThePreviousPositionAndSeekPaths() {
        for (os in listOf(DesktopHostOs.WINDOWS, DesktopHostOs.LINUX, DesktopHostOs.UNKNOWN)) {
            assertContentEquals(longArrayOf(12_345, 0), readDesktopCaptionPosition(os, { 12_345 }, {
                throw UnsatisfiedLinkError("missing position sample")
            }))
            var seeks = 0
            sendDesktopCaptionSeek(os, { seeks++ }, { throw UnsatisfiedLinkError("missing replay seek") })
            assertEquals(1, seeks)
        }
    }

    @Test
    fun anOlderLibraryFallsBackToThePreviousPositionPath() {
        assertContentEquals(longArrayOf(12_345, 0), readDesktopCaptionPosition(DesktopHostOs.MACOS, { 12_345 }, {
            throw UnsatisfiedLinkError("missing position sample")
        }))
    }

    @Test
    fun aSupportedDesktopKeepsItsRequestAndPositionSample() {
        var seeks = 0
        sendDesktopCaptionSeek(DesktopHostOs.MACOS, { error("unexpected legacy seek") }, { seeks++ })
        assertEquals(1, seeks)
        assertContentEquals(longArrayOf(12_345, 7, 42), readDesktopCaptionPosition(DesktopHostOs.MACOS,
            { error("unexpected legacy position") }, { longArrayOf(12_345, 7, 42) }))
    }
}
