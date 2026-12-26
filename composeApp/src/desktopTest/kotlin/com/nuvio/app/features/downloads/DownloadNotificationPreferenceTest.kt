package com.nuvio.app.features.downloads

import com.nuvio.app.core.storage.DesktopStorage
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlin.test.*

class DownloadNotificationPreferenceTest {
    @Test fun acceptedWritesSurviveNavigationAndRemainOrderedOnDisk() = runBlocking {
        val root = Files.createTempDirectory("notification-preference")
        val store = DesktopStorage.Store(root.resolve("preferences.json"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val writer = DownloadNotificationPreferenceWriter(scope, { true }, {
            if (!it) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            store.putString("enabled", it.toString())
        })
        try {
            writer.load().await()
            val first = writer.setEnabled(false)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(writer.enabled.value, "Only a durable write changes the switch")
            val last = writer.setEnabled(true)
            val navigation = launch { last.await() }
            navigation.cancelAndJoin()
            release.countDown()
            withTimeout(5_000) { writer.flush().await() }
            assertTrue(first.isCompleted && last.isCompleted)
            assertTrue(writer.enabled.value)
            assertEquals("true", DesktopStorage.Store(root.resolve("preferences.json")).getString("enabled"))
        } finally { release.countDown(); scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun failedWritesKeepTheDurableValueAndLaterChangesStillWork() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var fail = true
        val writer = DownloadNotificationPreferenceWriter(scope, { true }, { if (fail) error("Store is busy") })
        try {
            writer.load().await()
            assertFailsWith<IllegalStateException> { writer.setEnabled(false).await() }
            assertTrue(writer.enabled.value)
            fail = false
            writer.setEnabled(false).await()
            assertFalse(writer.enabled.value)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }
}
