package com.nuvio.app.features.servers

import co.touchlab.kermit.Logger
import com.nuvio.app.features.player.AndroidPlaybackEngine
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamProxyHeaders
import com.nuvio.app.isIos
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.time.Clock

internal object ServerPlayback {
    private val log = Logger.withTag("ServerPlayback")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = SynchronizedObject()
    private val active = mutableMapOf<String, ActivePlayback>()

    suspend fun prepare(stream: StreamItem): StreamItem {
        val target = stream.serverTarget ?: return stream
        val (provider, playback, session) = ServerRepository.call(target.item.connectionId) { provider, session ->
            Triple(provider, provider.preparePlayback(session, ServerPlaybackRequest(target, capabilities())), session)
        }
        val retired = synchronized(lock) {
            // Retire sessions that never started before adding the new one. Doing it the other way
            // round removes the new session too whenever it shares its address with an orphan.
            val orphans = active.filterValues { !it.started }.keys.toList().mapNotNull(active::remove)
            // A started session at the same address is being replaced: stop it, or its report
            // worker keeps running and the server never hears that playback ended.
            val replaced = active.put(playback.url, ActivePlayback(provider, session, playback))
            orphans + listOfNotNull(replaced)
        }
        retired.forEach { it.stop() }
        return stream.copy(
            url = playback.url,
            externalSubtitles = playback.subtitles + stream.externalSubtitles,
            behaviorHints = stream.behaviorHints.copy(
                proxyHeaders = playback.headers.takeIf { it.isNotEmpty() }?.let { StreamProxyHeaders(request = it) },
            ),
        )
    }

    suspend fun fallback(url: String): ServerPlaybackSession? {
        val failed = synchronized(lock) { active[url] } ?: return null
        if (failed.playback.playMethod != ServerPlayMethod.DIRECT_PLAY) return null
        return restart(url, failed, audioStreamIndex = null, subtitleStreamIndex = null)
    }

    suspend fun switchAudio(url: String, audioStreamIndex: Int): ServerPlaybackSession? {
        val current = synchronized(lock) { active[url] } ?: return null
        if (current.playback.playMethod == ServerPlayMethod.DIRECT_PLAY) return null
        return restart(url, current, audioStreamIndex, current.playback.burnInSubtitles.selectedIndex())
    }

    suspend fun switchSubtitle(url: String, subtitleStreamIndex: Int?): ServerPlaybackSession? {
        val current = synchronized(lock) { active[url] } ?: return null
        if (current.playback.playMethod == ServerPlayMethod.DIRECT_PLAY) return null
        return restart(url, current, current.playback.audioTracks.selectedIndex(), subtitleStreamIndex)
    }

    fun audioTracks(url: String?): List<ServerTrack> {
        val playback = session(url) ?: return emptyList()
        if (playback.playMethod == ServerPlayMethod.DIRECT_PLAY || playback.audioTracks.size < 2) return emptyList()
        return playback.audioTracks
    }

    fun burnInSubtitles(url: String?): List<ServerTrack> {
        val playback = session(url) ?: return emptyList()
        if (playback.playMethod == ServerPlayMethod.DIRECT_PLAY) return emptyList()
        return playback.burnInSubtitles
    }

    fun session(url: String?): ServerPlaybackSession? = url?.let { synchronized(lock) { active[it] } }?.playback

    suspend fun newerResumePositionMs(url: String?, savedAtEpochMs: Long?): Long? {
        val current = url?.let { synchronized(lock) { active[it] } } ?: return null
        val state = try {
            withTimeoutOrNull(RESUME_TIMEOUT_MS) {
                ServerRepository.callForPlayback(current.session) { provider, session ->
                    provider.details(session, current.playback.target.item.itemId)
                }.userStates.firstOrNull()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.w { "Reading the resume point for ${current.label} failed: ${error.serverFailure()}" }
            null
        } ?: return null
        val lastPlayed = state.lastPlayedEpochMs
            ?.takeIf { !state.played && state.positionMs > 0L && state.durationMs > 0L }
            ?: return null
        if (savedAtEpochMs != null && savedAtEpochMs >= lastPlayed) return null
        log.i { "Resuming ${current.label} from the server at ${state.positionMs}ms" }
        return state.positionMs
    }

    fun isServerSource(url: String?): Boolean = url != null && synchronized(lock) { url in active }

    fun onPlaybackSnapshot(
        url: String?,
        positionMs: Long,
        isPlaying: Boolean,
        isLoading: Boolean,
        isEnded: Boolean,
    ) {
        val playback = url?.let { synchronized(lock) { active[it] } } ?: return
        if (isEnded) {
            playback.onEnded(positionMs)
            stop(url)
            return
        }
        playback.onSnapshot(positionMs, isPlaying, isLoading)
    }

    fun stop(url: String?) {
        val playback = url?.let { synchronized(lock) { active.remove(it) } } ?: return
        playback.stop()
    }

    /** Sessions live for the process, so a test that fails part-way must not leave one for the next test. */
    internal fun stopAllForTest() {
        val remaining = synchronized(lock) { active.values.toList().also { active.clear() } }
        remaining.forEach { it.stop() }
    }

    private suspend fun restart(
        url: String,
        current: ActivePlayback,
        audioStreamIndex: Int?,
        subtitleStreamIndex: Int?,
    ): ServerPlaybackSession? {
        val request = ServerPlaybackRequest(
            target = current.playback.target,
            capabilities = capabilities().copy(allowDirectPlay = false),
            audioStreamIndex = audioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex,
        )
        val playback = runCatching {
            ServerRepository.callForPlayback(current.session) { provider, session -> provider.preparePlayback(session, request) }
        }
            .onFailure { if (it is CancellationException) throw it }
            .onFailure { log.w { "Playback restart for ${current.label} failed: ${it.serverFailure()} (${it.message})" } }
            .getOrNull()
            ?: return null
        stop(url)
        synchronized(lock) { active[playback.url] = ActivePlayback(current.provider, current.session, playback) }
        return playback
    }

    private fun List<ServerTrack>.selectedIndex(): Int? = firstOrNull { it.selected }?.index

    private fun capabilities() = ServerPlayerCapabilities(
        directPlayAll = isIos ||
            PlayerSettingsRepository.uiState.value.androidPlaybackEngine == AndroidPlaybackEngine.Libmpv,
    )

    /** A queued report with its enqueue order, so stale progress reports can be skipped. */
    private class QueuedEvent(val sequence: Long, val event: ServerPlaybackEvent)

    private class ActivePlayback(
        val provider: ServerProvider,
        val session: ServerSession,
        val playback: ServerPlaybackSession,
    ) {
        val label = "${provider.id} item ${playback.target.item.itemId}"
        // Control events (start, pause, resume, stop) must never be lost, so they keep an
        // unbounded queue. Progress reports are only position updates: they use a bounded queue
        // that drops the oldest report when the server cannot keep up with the network.
        private val controlEvents = Channel<QueuedEvent>(Channel.UNLIMITED)
        private val progressEvents = Channel<QueuedEvent>(
            capacity = PROGRESS_EVENT_BUFFER,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        var started = false
            private set
        private var lastPositionMs = 0L
        private var paused = false
        private var lastReportPositionMs = 0L
        private var lastReportAtMs = 0L
        private var sequence = 0L

        init {
            log.i { "Prepared $label as ${playback.playMethod} ${playback.transcodeReasons}" }
            scope.launch {
                var lastControlSequence = -1L
                merge(controlEvents.receiveAsFlow(), progressEvents.receiveAsFlow()).collect { queued ->
                    val event = queued.event
                    if (event.type == ServerPlaybackEventType.PROGRESS) {
                        if (queued.sequence < lastControlSequence) {
                            // Queued before the last control event: it would report a stale state.
                            return@collect
                        }
                    } else {
                        lastControlSequence = queued.sequence
                    }
                    try {
                        val sent = withTimeoutOrNull(REPORT_TIMEOUT_MS) {
                            ServerRepository.callForPlayback(session) { server, current -> server.report(current, playback, event) }
                        }
                        when {
                            sent == null -> log.w { "Playback report ${event.type} for $label timed out" }
                            event.type != ServerPlaybackEventType.PROGRESS -> {
                                log.i { "Playback report ${event.type} for $label sent at ${event.positionMs}ms" }
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        log.w { "Playback report ${event.type} for $label failed: ${error.serverFailure()} (${error.message})" }
                    }
                }
            }
        }

        fun onSnapshot(positionMs: Long, isPlaying: Boolean, isLoading: Boolean) = synchronized(lock) {
            // A loading sample carries no playhead (it reads zero), so it must not replace the
            // last real position: the stop report would then tell the server to resume from zero.
            if (!isLoading) lastPositionMs = positionMs
            if (!started) {
                if (isPlaying && !isLoading) {
                    started = true
                    send(ServerPlaybackEventType.START, positionMs, isPaused = false)
                }
                return@synchronized
            }
            if (isLoading) return@synchronized
            val now = nowMs()
            val elapsed = now - lastReportAtMs
            val expected = lastReportPositionMs + if (paused) 0L else elapsed
            when {
                paused == isPlaying -> {
                    paused = !isPlaying
                    send(if (paused) ServerPlaybackEventType.PAUSE else ServerPlaybackEventType.RESUME, positionMs, paused)
                }
                abs(positionMs - expected) > SEEK_THRESHOLD_MS ||
                    (isPlaying && elapsed >= PROGRESS_INTERVAL_MS) -> {
                    send(ServerPlaybackEventType.PROGRESS, positionMs, paused)
                }
            }
        }

        /** The end of the file can arrive with the clock already reset; never move the stop point back. */
        fun onEnded(positionMs: Long) = synchronized(lock) {
            if (positionMs > lastPositionMs) lastPositionMs = positionMs
        }

        fun stop() = synchronized(lock) {
            // A session that never played and has no position must not report a stop at zero:
            // the server would take it as the new resume point.
            send(ServerPlaybackEventType.STOP, lastPositionMs, isPaused = true, played = started || lastPositionMs > 0L)
            controlEvents.close()
            while (progressEvents.tryReceive().isSuccess) {
                // Drop pending progress reports; the session is over.
            }
            progressEvents.close()
        }

        private fun send(type: ServerPlaybackEventType, positionMs: Long, isPaused: Boolean, played: Boolean = true) {
            lastReportAtMs = nowMs()
            lastReportPositionMs = positionMs
            val queued = QueuedEvent(sequence++, ServerPlaybackEvent(type, positionMs, isPaused, played))
            if (type == ServerPlaybackEventType.PROGRESS) {
                progressEvents.trySend(queued)
            } else {
                controlEvents.trySend(queued)
            }
        }
    }

    private fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()

    private const val PROGRESS_INTERVAL_MS = 10_000L
    private const val PROGRESS_EVENT_BUFFER = 8
    private const val SEEK_THRESHOLD_MS = 5_000L
    private const val REPORT_TIMEOUT_MS = 10_000L
    private const val RESUME_TIMEOUT_MS = 2_000L
}
