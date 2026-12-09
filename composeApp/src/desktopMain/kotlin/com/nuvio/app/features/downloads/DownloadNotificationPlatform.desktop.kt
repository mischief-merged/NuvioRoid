package com.nuvio.app.features.downloads

import com.nuvio.app.core.deeplink.AppDeepLinkRepository
import com.nuvio.app.core.deeplink.buildDownloadsDeepLinkUrl
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.player.desktop.NativePlayerBridge
import com.nuvio.app.features.player.desktop.DesktopHostOs
import com.nuvio.app.features.profiles.ProfileRepository
import java.awt.KeyboardFocusManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString

internal sealed interface DownloadNotificationCommand {
    data class Started(val request: SeasonBatchRequest) : DownloadNotificationCommand
    data class Finished(val request: SeasonBatchRequest, val summary: SeasonBatchSummary) : DownloadNotificationCommand
    data object Observe : DownloadNotificationCommand
}

internal class DownloadNotificationCommandQueue {
    private val active = AtomicReference<Channel<DownloadNotificationCommand>?>(null)

    fun start(): Channel<DownloadNotificationCommand> {
        val commands = Channel<DownloadNotificationCommand>(Channel.UNLIMITED)
        check(active.compareAndSet(null, commands)) { "Download notification worker is already running" }
        return commands
    }

    fun stop(commands: Channel<DownloadNotificationCommand>) {
        active.compareAndSet(commands, null)
        // Cancel also discards queued requests when the window runtime stops.
        commands.cancel()
    }

    fun send(command: DownloadNotificationCommand) {
        active.get()?.trySend(command)
    }
}

internal actual object DownloadNotificationPlatform {
    internal val commandQueue = DownloadNotificationCommandQueue()
    actual fun batchStarted(request: SeasonBatchRequest) { commandQueue.send(DownloadNotificationCommand.Started(request)) }
    actual fun batchFinished(request: SeasonBatchRequest, summary: SeasonBatchSummary) { commandQueue.send(DownloadNotificationCommand.Finished(request, summary)) }
}

internal class DownloadNotificationStore {
    private val json = Json { ignoreUnknownKeys = true }
    private val store get() = DesktopStorage.store("download_notifications")
    fun load(profile: Int): DownloadNotificationState = runCatching {
        store.getString("profile_$profile")?.let { json.decodeFromString<DownloadNotificationState>(it) }
    }.getOrNull() ?: DownloadNotificationState()
    fun save(profile: Int, state: DownloadNotificationState) {
        store.putString("profile_$profile", json.encodeToString(state))
    }
}

internal class DownloadNotificationLifetime {
    private val closing = AtomicBoolean(false)
    private val worker = AtomicReference<Job?>(null)
    val running: Boolean get() = !closing.get()
    fun attach(job: Job): Boolean {
        check(worker.compareAndSet(null, job))
        return running
    }
    fun detach(job: Job) { worker.compareAndSet(job, null) }
    fun shutdownAndAwait() {
        closing.set(true)
        val job = worker.get() ?: return
        runBlocking { job.cancelAndJoin() }
    }
}

/** All policy runs on a worker. Native callbacks only read current state or schedule navigation. */
internal object DesktopDownloadNotifications {
    private val lifetime = DownloadNotificationLifetime()
    fun shutdownAndAwait() {
        lifetime.shutdownAndAwait()
        if (DesktopHostOs.current == DesktopHostOs.MACOS && DownloadNotificationPreferences.ready.value) {
            runBlocking { DownloadNotificationPreferences.flush() }
        }
    }

    private data class Delivery(val profile: Int, val notice: DownloadNotice, val expires: Long)

    private fun context(): DownloadNotificationContext {
        val screen = DownloadNotificationVisibility.screen.value
        val active = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow?.isVisible == true
        return downloadNotificationContext(DownloadNotificationPreferences.enabled.value, screen, active,
            DownloadNotificationVisibility.windowFullscreen.value)
    }

    private fun reasons(snapshot: DownloadsUiState): Set<DownloadHoldReason> = downloadHoldReasons(
        snapshot.items, LimitedConnections.hold.state.value,
        DownloadFolders.controller.state.value, SeasonBatchDownloads.titlesInFlight.value + SourceReplacements.progress.value.keys,
    )

    suspend fun run(
        native: DownloadNotificationNative = MacDownloadNotifications,
        runtime: DownloadNotificationLifetime = lifetime,
        contextProvider: () -> DownloadNotificationContext = ::context,
        loadPreferences: suspend () -> Unit = { DownloadNotificationPreferences.load() },
        pollMs: Long = 100,
        showWindow: () -> Unit,
    ) = withContext(Dispatchers.IO) {
        supervisorScope {
            val worker = currentCoroutineContext()[Job]!!
            val attached = runtime.attach(worker)
            // Cancelled delivery children can still own an in-flight native call.
            worker.invokeOnCompletion { runtime.detach(worker) }
            val alive = AtomicBoolean(attached)
            val store = DownloadNotificationStore()
            val decisions = mutableMapOf<Int, DownloadNotificationDecisions>()
            val pending = ConcurrentHashMap<String, Delivery>()
            fun mayDeliver(identifier: String): Boolean {
                val delivery = pending[identifier] ?: return false
                val snapshot = DownloadsRepository.uiState.value
                return alive.get() && runtime.running && contextProvider().allowsNotification &&
                    delivery.profile == snapshot.profileId && delivery.profile == ProfileRepository.activeProfileId &&
                    delivery.expires > System.currentTimeMillis() &&
                    (delivery.notice !is DownloadNotice.Held || delivery.notice.reason in reasons(snapshot))
            }
            val commands = DownloadNotificationPlatform.commandQueue.start()
            var installed = false
            try {
                if (!attached) return@supervisorScope
                installed = runCatching {
                    if (native === MacDownloadNotifications) NativePlayerBridge.ensureLoaded()
                    native.install(object : MacDownloadNotificationListener {
                        override fun canPresent(identifier: String): Boolean = mayDeliver(identifier)
                        override fun openDownloads() {
                            if (!alive.get() || !runtime.running) return
                            SwingUtilities.invokeLater {
                                if (!alive.get() || !runtime.running) return@invokeLater
                                showWindow()
                                AppDeepLinkRepository.handleUrl(buildDownloadsDeepLinkUrl())
                            }
                        }
                    })
                }.getOrDefault(false)
                if (!installed) DownloadNotificationPreferences.authorization.value = 3
                // Progress bytes do not change policy or cause storage writes.
                launch { DownloadsRepository.uiState.map { it.withoutProgress() }.distinctUntilChanged().collect { commands.send(DownloadNotificationCommand.Observe) } }
                launch { LimitedConnections.hold.state.collect { commands.send(DownloadNotificationCommand.Observe) } }
                launch { DownloadFolders.controller.state.collect { commands.send(DownloadNotificationCommand.Observe) } }
                launch { SeasonBatchDownloads.titlesInFlight.collect { commands.send(DownloadNotificationCommand.Observe) } }
                launch { SourceReplacements.progress.collect { commands.send(DownloadNotificationCommand.Observe) } }
                launch { ProfileRepository.state.collect { commands.send(DownloadNotificationCommand.Observe) } }
                launch {
                    var lastRefresh = System.nanoTime() - 5_000_000_000L
                    while (true) {
                        if (installed) {
                            val now = System.nanoTime()
                            if (now - lastRefresh >= 5_000_000_000L) {
                                native.refreshAuthorization()
                                lastRefresh = now
                            }
                            DownloadNotificationPreferences.authorization.value = native.authorization()
                        }
                        // Startup samples the native result promptly without repeating system lookups.
                        delay(if (DownloadNotificationPreferences.authorization.value == -1) pollMs else 5_000)
                    }
                }
                // A temporary preference lock does not misreport native availability or end the worker.
                while (true) {
                    try { loadPreferences(); break }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { delay(maxOf(pollMs, 1_000)) }
                }
                for (command in commands) {
                    try {
                        val snapshot = DownloadsRepository.uiState.value
                        val profile = when (command) {
                            is DownloadNotificationCommand.Started -> command.request.appProfileId
                            is DownloadNotificationCommand.Finished -> command.request.appProfileId
                            DownloadNotificationCommand.Observe -> snapshot.profileId
                        } ?: continue
                        val policy = decisions.getOrPut(profile) { DownloadNotificationDecisions(store.load(profile)).also { it.restore() } }
                        val before = policy.state
                        when (command) {
                            is DownloadNotificationCommand.Started -> policy.begin(command.request.notificationRunId, command.request)
                            is DownloadNotificationCommand.Finished -> policy.finish(command.request.notificationRunId, command.request, command.summary)
                            DownloadNotificationCommand.Observe -> Unit
                        }
                        val active = profile == ProfileRepository.activeProfileId && profile == snapshot.profileId
                        val currentContext = contextProvider()
                        val ctx = currentContext.copy(enabled = active && currentContext.enabled)
                        val notices = if (active) {
                            policy.holds(reasons(snapshot), ctx) + policy.observe(snapshot.items, snapshot.checkingIds, ctx)
                        } else emptyList()
                        // Consume first: a failure or a process exit cannot repeat an alert for every file.
                        if (before != policy.state) store.save(profile, policy.state)
                        pending.entries.removeIf { it.value.expires <= System.currentTimeMillis() }
                        if (!installed) continue
                        notices.forEach { notice ->
                            val key = "download-${UUID.randomUUID()}"
                            pending[key] = Delivery(profile, notice, System.currentTimeMillis() + 300_000)
                            launch {
                                try {
                                    val allowed = withTimeoutOrNull(300_000) {
                                        while (native.authorization() == -1) {
                                            if (!mayDeliver(key)) return@withTimeoutOrNull false
                                            delay(pollMs)
                                        }
                                        if (!mayDeliver(key)) return@withTimeoutOrNull false
                                        while (native.authorization() == 0) {
                                            val asked = native.requestAuthorization(key)
                                            // A refused request can share another prompt or already have permission.
                                            var shared = false
                                            while (native.authorizationRequestPending()) {
                                                if (!mayDeliver(key)) return@withTimeoutOrNull false
                                                shared = !asked
                                                delay(pollMs)
                                            }
                                            // The request this one waited on can be dropped before the prompt is
                                            // shown, when its own notice stopped applying. Then this one asks.
                                            if (!shared || !mayDeliver(key)) break
                                        }
                                        native.authorization() == 2 && mayDeliver(key)
                                    } == true
                                    DownloadNotificationPreferences.authorization.value = native.authorization()
                                    if (allowed) {
                                        val (title, body) = downloadNotificationText(notice)
                                        native.post(key, title, body)
                                    } else pending.remove(key)
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { pending.remove(key) }
                            }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Notification storage or delivery never stops a transfer. */ }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Transfers outlive notification failures. */ }
            finally {
                alive.set(false)
                DownloadNotificationPlatform.commandQueue.stop(commands)
                pending.clear()
                if (installed) native.uninstall()
            }
        }
    }
}

internal suspend fun downloadNotificationText(notice: DownloadNotice): Pair<String, String> = when (notice) {
    is DownloadNotice.Held -> getString(Res.string.download_notification_held) to getString(when (notice.reason) {
        DownloadHoldReason.Hotspot -> Res.string.download_notification_hotspot
        DownloadHoldReason.LowData -> Res.string.download_notification_low_data
        DownloadHoldReason.SlowNetwork -> Res.string.download_notification_slow
        DownloadHoldReason.BlockedNetwork -> Res.string.download_notification_blocked_network
        DownloadHoldReason.StorageLimit -> Res.string.download_notification_storage
        DownloadHoldReason.DiskSpace -> Res.string.download_notification_disk
        DownloadHoldReason.FolderMissing -> Res.string.download_notification_folder
        DownloadHoldReason.SourceFailure -> Res.string.download_notification_source
    })
    is DownloadNotice.Season -> {
        val name = safeDownloadNotificationTitle(notice.title) ?: getString(Res.string.download_notification_show)
        val title = if (notice.movies) getString(Res.string.download_notification_batch, name)
            else getString(Res.string.download_notification_season, name, notice.season)
        val body = getString(when {
            notice.movies && notice.failed > 0 -> Res.string.download_notification_movies_failed
            notice.movies -> Res.string.download_notification_movies_done
            notice.failed > 0 -> Res.string.download_notification_episodes_failed
            else -> Res.string.download_notification_episodes_done
        }, *if (notice.failed > 0) arrayOf<Any>(notice.episodes - notice.failed, notice.episodes, notice.failed) else arrayOf<Any>(notice.episodes))
        title to body
    }
}
