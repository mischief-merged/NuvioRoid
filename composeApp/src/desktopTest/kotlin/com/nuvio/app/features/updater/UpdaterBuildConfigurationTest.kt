package com.nuvio.app.features.updater

import com.nuvio.app.core.build.AppFeaturePolicy
import kotlin.test.Test
import kotlin.test.assertEquals

class UpdaterBuildConfigurationTest {
    @Test fun `compiled feed setting controls the feature and selects the fork channel`() {
        val location = NuvioRoidUpdateConfig.FEED_LOCATION
        val mac = System.getProperty("os.name").contains("mac", ignoreCase = true)
        assertEquals(mac && location.isNotBlank(), AppFeaturePolicy.inAppUpdaterEnabled)
        assertEquals(UpdateFeedKind.PUBLIC_GITHUB, UpdateFeedSelector.currentFeed(configuredFeedLocation = "public").info.kind)
        assertEquals("mischief-merged/NuvioRoid", UpdateFeedSelector.currentFeed(configuredFeedLocation = "public").info.location)
        assertEquals(UpdateFeedKind.PRIVATE_MANIFEST, UpdateFeedSelector.currentFeed(configuredFeedLocation = "https://example.test/feed.json").info.kind)
    }
}
