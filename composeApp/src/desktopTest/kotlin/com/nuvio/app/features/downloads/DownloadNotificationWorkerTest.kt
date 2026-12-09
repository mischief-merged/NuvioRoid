package com.nuvio.app.features.downloads

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.profiles.ProfileRepository
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlin.test.*

class DownloadNotificationWorkerTest {
    private class Backend : DownloadsBackend {
        val payloads = mutableMapOf<Int, String>()
        var beforeRead: (Int) -> Unit = {}
        override fun loadPayload(): String? = loadPayload(ProfileRepository.activeProfileId)
        override fun loadPayload(profileId: Int): String? { beforeRead(profileId); return payloads[profileId] }
        override fun savePayload(payload: String) { payloads[ProfileRepository.activeProfileId] = payload }
        override fun savePayload(profileId: Int, payload: String) { payloads[profileId] = payload }
        override fun restoreItem(item: DownloadItem) = item
        override fun start(request: DownloadPlatformRequest, onProgress: (Long, Long?) -> Unit,
            onSuccess: (String, Long?) -> Unit, onFailure: (String) -> Unit, onPaused: () -> Unit): DownloadsTaskHandle =
            object : DownloadsTaskHandle { override fun cancel() = Unit }
        override fun removeFile(localFileUri: String?) = error("No file removal expected")
        override fun removePartialFile(destinationFileName: String) = error("No file removal expected")
        override fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String): String? =
            localFileUri?.let { DownloadsPlatformDownloader.resolveLocalFileUri(it, destinationFileName) }
        override fun inspectFile(localFileUri: String): DownloadedFileFacts? = inspectDownloadedFile(localFileUri)
    }
    private class Native : DownloadNotificationNative {
        lateinit var listener: MacDownloadNotificationListener
        val installed = CompletableDeferred<Unit>()
        val posts = CopyOnWriteArrayList<Pair<String, String>>()
        val authorizationReads = AtomicInteger()
        val requests = AtomicInteger()
        @Volatile var status = 2
        private val asking = AtomicBoolean(false)
        var pending: Boolean
            get() = asking.get()
            set(value) { asking.set(value) }
        fun beginRequest(): Boolean = asking.compareAndSet(false, true)
        var onRequest: (String) -> Boolean = { false }
        @Volatile var removed = false
        var beforeUninstall: () -> Unit = {}
        var beforePost: () -> Unit = {}
        override fun install(listener: MacDownloadNotificationListener): Boolean {
            this.listener = listener; installed.complete(Unit); return true
        }
        override fun uninstall() { beforeUninstall(); removed = true }
        override fun refreshAuthorization() = Unit
        override fun authorization(): Int { authorizationReads.incrementAndGet(); return status }
        override fun authorizationRequestPending() = pending
        override fun requestAuthorization(identifier: String): Boolean { requests.incrementAndGet(); return onRequest(identifier) }
        override fun post(identifier: String, title: String, body: String) {
            beforePost()
            if (listener.canPresent(identifier)) posts += title to body
        }
    }
    private val oldBackend = DownloadsRepository.backend
    private val oldBefore = DownloadsRepository.beforeCatalogLoad
    private val oldProfile = ProfileRepository.activeProfileId
    private val backend = Backend()
    private lateinit var root: java.nio.file.Path
    private lateinit var scope: CoroutineScope
    private lateinit var native: Native
    private lateinit var worker: Job
    private val opened = AtomicInteger()

    @BeforeTest fun setup() {
        root = Files.createTempDirectory("notification-worker")
        DesktopStorage.setRootDirForTest(root)
        DownloadsRepository.clearLocalState()
        DownloadsRepository.beforeCatalogLoad = {}
        DownloadsRepository.backend = backend
        ProfileRepository.setActiveProfileIdForTest(1)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        native = Native()
    }
    @AfterTest fun cleanup() = runBlocking {
        scope.coroutineContext[Job]!!.cancelAndJoin()
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = oldBackend
        DownloadsRepository.beforeCatalogLoad = oldBefore
        ProfileRepository.setActiveProfileIdForTest(oldProfile)
        DownloadNotificationPreferences.load()
        DesktopStorage.setRootDirForTest(null)
    }
    private fun item(episode: Int = 1, status: DownloadStatus = DownloadStatus.Paused) = DownloadItem(
        "episode-$episode", "series", "worker-show", "series", "worker-show:1:$episode", "Show",
        seasonNumber = 1, episodeNumber = episode, streamTitle = "file", providerName = "", sourceUrl = "https://example.invalid/video",
        fileName = "episode-$episode.mp4", status = status, createdAtEpochMs = 1, updatedAtEpochMs = 1,
    )
    private fun load(items: List<DownloadItem>, profile: Int = 1) {
        backend.payloads[profile] = DownloadsCodec.encode(items, null)
        DownloadsRepository.onProfileChanged()
    }
    private suspend fun start(loadPreferences: suspend () -> Unit = { DownloadNotificationPreferences.load() },
        lifetime: DownloadNotificationLifetime = DownloadNotificationLifetime()) {
        worker = scope.launch { DesktopDownloadNotifications.run(native, lifetime,
            contextProvider = { DownloadNotificationContext() }, loadPreferences = loadPreferences, pollMs = 10) { opened.incrementAndGet() } }
        withTimeout(5_000) { native.installed.await() }
    }
    private suspend fun until(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(10) }

    @Test fun profileSwitchNeverConsumesAnOldListUnderTheNewPolicy() = runBlocking {
        load(listOf(item().copy(pausedByFolder = true)))
        start()
        until { native.posts.size == 1 }
        val saved = DownloadNotificationState(batches = mapOf("saved" to DownloadNotificationBatch(
            "Second show", 1, false, mapOf("absent" to NotificationEpisodeOutcome.Pending), true)))
        DownloadNotificationStore().save(2, saved)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        backend.beforeRead = { if (it == 2) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } }
        ProfileRepository.setActiveProfileIdForTest(2)
        val loading = scope.launch { DownloadsRepository.onProfileChanged() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            repeat(20) { DownloadNotificationPlatform.commandQueue.send(DownloadNotificationCommand.Observe) }
            delay(200)
            assertEquals(saved, DownloadNotificationStore().load(2))
            assertEquals(1, native.posts.size)
        } finally { release.countDown(); loading.join() }
    }

    fun actualSeasonWiringWaitsForExistingEpisodesAndPostsOnceAfterResume() = runBlocking {
        val items = (1..2).map { item(it) }
        load(items)
        start()
        val request = SeasonBatchRequest("series", "worker-show", "series", "Show", null, null, null, 1,
            (1..2).map { SeasonBatchEpisode("worker-show:1:$it", 1, it, "Episode", null) }, BatchQuality.BestAvailable)
        assertEquals(SeasonBatchStart.Started, SeasonBatchDownloads.start(request))
        until { SeasonBatchDownloads.running.value.isEmpty() && DownloadNotificationStore().load(1).batches.values.any { it.runnerFinished } }
        until { BatchRunSummaries.load(1).any { it.key == seasonBatchKey("worker-show", 1) } }
        assertTrue(native.posts.isEmpty())
        val content = ByteArray(24).apply {
            this[3] = 24
            "ftypisom".encodeToByteArray().copyInto(this, 4)
            "isommp42".encodeToByteArray().copyInto(this, 16)
        }
        load(items.map {
            val file = Files.write(root.resolve(it.fileName), content)
            it.copy(status = DownloadStatus.Completed, localFileUri = file.toUri().toString(),
                downloadedBytes = content.size.toLong(), totalBytes = content.size.toLong())
        })
        until { native.posts.size == 1 }
        DownloadNotificationPlatform.commandQueue.send(DownloadNotificationCommand.Observe)
        delay(100)
        assertEquals(1, native.posts.size)
        assertEquals("2 episodes are ready.", native.posts.single().second)
    }

    @Test fun preferenceLoadRetriesWithoutDisablingTheWorker() = runBlocking {
        load(listOf(item().copy(pausedByFolder = true)))
        native.status = 1
        val reads = AtomicInteger()
        start(loadPreferences = {
            if (reads.incrementAndGet() < 3) error("Store is busy")
            DownloadNotificationPreferences.load()
        })
        until { DownloadNotificationPreferences.authorization.value == 1 && reads.get() >= 3 }
        assertTrue(worker.isActive)
        assertTrue(native.posts.isEmpty())
        assertTrue(DownloadNotificationPreferences.ready.value)
    }

    @Test fun initialAuthorizationDoesNotWaitForTheFiveSecondRefresh() = runBlocking {
        load(emptyList())
        native.status = -1
        start()
        until { DownloadNotificationPreferences.authorization.value == -1 }
        native.status = 1
        withTimeout(1_000) { while (DownloadNotificationPreferences.authorization.value != 1) delay(10) }
    }

    @Test fun refusedPermissionRequestDoesNotStartAFiveMinutePoll() = runBlocking {
        load(listOf(item().copy(pausedByFolder = true)))
        native.status = 0
        start()
        until { native.requests.get() == 1 }
        delay(100)
        val reads = native.authorizationReads.get()
        delay(150)
        assertEquals(reads, native.authorizationReads.get())
        assertTrue(native.posts.isEmpty())
    }

    @Test fun concurrentNoticesShareThePendingPromptAndBothPostAfterGrant() = runBlocking {
        load(listOf(item().copy(pausedByFolder = true), item(2, DownloadStatus.Failed)))
        native.status = 0
        native.onRequest = { native.beginRequest() }
        start()
        until { native.requests.get() == 2 && native.pending }
        assertTrue(native.posts.isEmpty())
        native.status = 2
        native.pending = false
        until { native.posts.size == 2 }
        assertEquals(2, native.posts.distinct().size)
        DownloadNotificationPlatform.commandQueue.send(DownloadNotificationCommand.Observe)
        delay(100)
        assertEquals(2, native.posts.size)
    }

    @Test fun aNoticeAsksAgainWhenTheRequestItWaitedOnWasDroppedBeforeThePrompt() = runBlocking {
        load(listOf(item().copy(pausedByFolder = true), item(2, DownloadStatus.Failed)))
        native.status = 0
        native.onRequest = { native.beginRequest() }
        start()
        until { native.requests.get() == 2 && native.pending }
        // The first request ends without a prompt or an answer.
        native.pending = false
        until { native.requests.get() == 3 && native.pending }
        assertTrue(native.posts.isEmpty())
        native.status = 2
        native.pending = false
        until { native.posts.isNotEmpty() }
        delay(100)
        assertEquals(3, native.requests.get())
        // The first notice may also post if it was still waiting when the second one asked.
        assertTrue(native.posts.size in 1..2)
    }

    @Test fun aRefusedRequestStillPostsWhenPermissionWasJustGranted() = runBlocking {
        load(listOf(item().copy(pausedByFolder = true)))
        native.status = 0
        native.onRequest = { native.status = 2; false }
        start()
        until { native.posts.size == 1 }
        assertEquals(1, native.requests.get())
    }

    @Test fun denyingTheSharedPromptStopsPollingAndPostsNothing() = runBlocking {
        load(listOf(item().copy(pausedByFolder = true), item(2, DownloadStatus.Failed)))
        native.status = 0
        native.onRequest = { native.beginRequest() }
        start()
        until { native.requests.get() == 2 && native.pending }
        native.status = 1
        native.pending = false
        delay(100)
        val reads = native.authorizationReads.get()
        delay(150)
        assertEquals(reads, native.authorizationReads.get())
        assertTrue(native.posts.isEmpty())
    }

    @Test fun cancellationKeepsTheWorkerTrackedUntilDeliveryCallsReturn() = runBlocking {
        load(listOf(item().copy(pausedByFolder = true)))
        val lifetime = DownloadNotificationLifetime()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        native.beforePost = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        start(lifetime = lifetime)
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            worker.cancel()
            until { native.removed }
            delay(50)
            val shutdown = scope.async(Dispatchers.IO) { lifetime.shutdownAndAwait() }
            delay(100)
            assertFalse(shutdown.isCompleted, "Delivery still owns the worker until the native call returns")
            release.countDown()
            withTimeout(5_000) { shutdown.await(); worker.join() }
        } finally { release.countDown() }
        assertTrue(native.posts.isEmpty())
    }

    @Test fun desktopQuitWaitsForNotificationTeardownWithoutBlockingTheInterface() = runBlocking {
        load(emptyList())
        val lifetime = DownloadNotificationLifetime()
        start(lifetime = lifetime)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exited = CompletableDeferred<Boolean>()
        native.beforeUninstall = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        try {
            javax.swing.SwingUtilities.invokeAndWait {
                com.nuvio.app.performDesktopQuit(
                    coordinator = com.nuvio.app.features.player.desktop.NativePlayerLifecycleCoordinator(),
                    shutdownServices = {}, shutdownNotifications = { lifetime.shutdownAndAwait() },
                    exitApplication = { exited.complete(native.removed) },
                )
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(exited.isCompleted)
            javax.swing.SwingUtilities.invokeAndWait {}
        } finally { release.countDown() }
        assertTrue(withTimeout(5_000) { exited.await() })
        worker.join()
    }

    @Test fun shutdownAwaitsUninstallAndRejectsQueuedNavigation() = runBlocking {
        load(emptyList())
        val lifetime = DownloadNotificationLifetime()
        start(lifetime = lifetime)
        val queued = CountDownLatch(1)
        val release = CountDownLatch(1)
        javax.swing.SwingUtilities.invokeLater { queued.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        try {
            assertTrue(queued.await(5, TimeUnit.SECONDS))
            native.listener.openDownloads()
            withContext(Dispatchers.IO) { lifetime.shutdownAndAwait() }
            assertTrue(native.removed)
            worker.join()
            assertFalse(native.listener.canPresent("download-old"))
            native.listener.openDownloads()
        } finally { release.countDown() }
        javax.swing.SwingUtilities.invokeAndWait {}
        assertEquals(0, opened.get())
    }
}
