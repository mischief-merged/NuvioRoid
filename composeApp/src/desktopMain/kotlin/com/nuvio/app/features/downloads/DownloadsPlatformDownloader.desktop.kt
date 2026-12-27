package com.nuvio.app.features.downloads

import com.nuvio.app.core.network.NetworkStatusRepository
import com.nuvio.app.core.storage.DesktopStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_error_not_enough_space
import nuvio.composeapp.generated.resources.downloads_error_not_durable
import org.jetbrains.compose.resources.getString
import java.awt.Desktop
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import nuvio.composeapp.generated.resources.downloads_error_file_checksum
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createDirectories

private val desktopDownloadHttpClient = com.nuvio.app.core.network.guardedHttpClient()
    .connectTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
    .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
    .build()

/**
 * Reads torrent downloads from the local streaming engine. Local addresses stay blocked for every other
 * download; this client trusts the loopback names only, and is used only for a torrent download's stream.
 */
private val engineDownloadHttpClient = com.nuvio.app.core.network.guardedHttpClient(
    policy = com.nuvio.app.core.network.DestinationPolicy(trusted = ::isLoopbackHostName),
)
    .connectTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
    .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
    .build()

private fun isLoopbackHostName(host: String): Boolean =
    host.removePrefix("[").removeSuffix("]").lowercase() in setOf("127.0.0.1", "localhost", "::1")

/** What one transfer from the torrent engine ended with. */
private sealed interface EngineAttempt {
    class Done(val transfer: DownloadsPlatformDownloader.Transferred) : EngineAttempt
    class Stopped(val error: Throwable) : EngineAttempt
}

/** A stream from the engine that dropped. Checks, refusals and limits are not: they are handled as for any source. */
private fun Throwable.isDroppedEngineStream(): Boolean =
    this is IOException &&
        this !is PartialNotOurs &&
        this !is RefreshNeedsNewPartial &&
        this !is NeedsReplacementPartial &&
        this !is ExpiredDownloadLinkException &&
        this !is PageInsteadOfFile &&
        this !is com.nuvio.app.core.network.NetworkPolicyException

internal actual object DownloadsPlatformDownloader {
    /** The folder of the app's own downloads, and the one the "open" button shows when the default is away. */
    private val appDownloadsDir: File
        get() = File(DesktopStorage.rootDir.resolve("downloads").also { it.createDirectories() }.toUri())

    /**
     * A download that is stored as downloading was cut off when the app was closed. It is left as it
     * is, so that it is started again when the list is loaded and goes on from its partial file.
     * One the user paused is stored as paused and stays paused.
     */
    /** Whether the internet cannot be reached right now, asked when a source keeps failing. */
    internal var isOffline: suspend () -> Boolean = { !NetworkStatusRepository.isInternetReachable() }

    /** Free space on the volume of the downloads folder, or null when the system does not tell. Replaced in tests. */
    internal var freeBytesProvider: () -> Long? = UsePerLocationFreeSpace

    /** Free space on the volume of the location the item goes to, unless a test replaced [freeBytesProvider]. */
    private fun freeBytesFor(item: DownloadItem): Long? =
        if (freeBytesProvider !== UsePerLocationFreeSpace) freeBytesProvider() else DesktopDownloads.folders.freeBytesOf(item)

    /** How often the repository is told how far a transfer has come. The stored list is written each time. */
    internal var progressIntervalMs: Long = ProgressIntervalMs

    internal var waitBeforeRetry: suspend (delayMs: Long) -> Unit = { delay(it) }

    /** Retires a superseded partial file after its replacement finished cleanly. Defaults to the folder's Trash helper. */
    internal var trashPartial: ((java.nio.file.Path) -> Boolean)? = null

    /** Sends a removed partial to the Trash. Tests replace this so nothing reaches the system Trash. */
    internal var trashPartialFile: ((Path) -> Boolean)? = null

    /** Sends a removed download to the Trash. Tests replace this so nothing reaches the system Trash. */
    internal var trashRemovedFile: ((String) -> Boolean)? = null

    /** Most link refreshes tried in a row without making byte progress. */
    internal var maxLinkRefreshesWithoutProgress: Int = DefaultMaxLinkRefreshesWithoutProgress

    /** Total link refreshes allowed across one download run. */
    internal var maxTotalLinkRefreshes: Int = DefaultMaxTotalLinkRefreshes

    /** A transfer that receives nothing for this long is cut off and tried again. */
    internal var stallTimeoutMs: Long = 60_000L

    /** Subtitles tried at the start of a transfer are given up after this long. */
    internal const val StartSubtitlesTimeoutMs = 60_000L

    /**
     * Finished records are found only at their recorded address. An interrupted transfer checks its
     * recorded destination in start() before receiving bytes, in case publishing already finished.
     */
    actual fun restoreItem(item: DownloadItem): DownloadItem = item

    actual fun start(
        request: DownloadPlatformRequest,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
        onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
        onFailure: (message: String) -> Unit,
        onPaused: () -> Unit,
    ): DownloadsTaskHandle {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val handle = DesktopDownloadsTaskHandle(job)

        scope.launch {
            // A download goes to the location of its record. When that is away, or a move is
            // carrying the item, it waits and goes on by itself when it can.
            val folders = DesktopDownloads.folders
            if (folders.heldByFolder(request.item)) {
                onPaused()
                return@launch
            }
            // One writer per download. One that was paused may still be closing its file: it is waited for.
            if (!WriterTokens.acquire(request.item.id, WriterTokens.Kind.Writer, WriterWaitMs)) {
                onPaused()
                return@launch
            }
            try {
            val location = folders.locations.locationOfRecord(request.item.locationId, null)
            val downloadsDir = File(location.path.also { if (location.id == DownloadLocations.AppId) it.createDirectories() }.toUri())
            var request = request
            var destination = File(downloadsDir, request.destinationFileName)
            var tempFile = File(downloadsDir, request.item.activePartialFileName)
            val keptPartials = request.item.supersededPartials.toMutableList()
            fun retireAcceptedPartials() {
                if (!request.isCompletionAccepted()) return
                val retiredKeys = retireKeptPartials(
                    keptPartials = keptPartials,
                    fallbackDir = downloadsDir.toPath(),
                    downloadId = request.item.id,
                    folders = folders,
                    trashPartial = trashPartial ?: folders::moveToTrash,
                )
                if (retiredKeys.isNotEmpty()) {
                    keptPartials.removeAll { it.partialFileKey in retiredKeys }
                    request.onSupersededPartialsRetired(retiredKeys)
                }
            }
            // A previous process may have stopped after publishing but before verification saved Completed.
            // Check only the recorded address (or the recorded location and name for older records).
            val recovered = publishedDownloadToVerify(request.item, destination, tempFile)
            if (recovered != null) {
                if (!request.mayPublish()) {
                    onPaused()
                    return@launch
                }
                val uri = recovered.toURI().toString()
                // Recovery never grants permission to remove an existing finished file, even if checks fail.
                publishedKeys.remove(uri)
                if (!request.onPublished(uri, recovered.length(), null)) {
                    onFailure(runBlocking { getString(Res.string.downloads_error_not_durable) })
                    return@launch
                }
                onSuccess(uri, request.item.totalBytes ?: recovered.length())
                retireAcceptedPartials()
                return@launch
            }
            var knownIdentity: SourceFileIdentity? = request.item.totalBytes?.takeIf { it > 0L }?.let { total ->
                SourceFileIdentity(
                    totalBytes = total,
                    eTag = normalizeStrongETag(request.item.sourceETag),
                    lastModified = normalizeLastModified(request.item.sourceLastModified),
                )
            }
            var pendingFreshVerification: SourceFileIdentity? = if (request.item.pendingLinkVerification) {
                knownIdentity ?: SourceFileIdentity(null, null, null)
            } else {
                null
            }
            // The partial file is resumed, cut back or removed only when it is this download's own, proven by the
            // identity recorded when it was created. A file of that name that is not: left alone, and this download
            // takes a name that is free.
            val partial = OwnedPartial(request.item.partialFileKey, onCreated = { key -> request.onPartialCreated(key) })
            fun takeFreeName() {
                val name = freeDownloadName(downloadsDir.toPath(), request.destinationFileName)
                request = request.copy(
                    item = request.item.copy(
                        fileName = name,
                        partialFileKey = null,
                        partialFileName = null,
                        sourceETag = null,
                        sourceLastModified = null,
                        pendingLinkVerification = false,
                    ),
                )
                request.onFileNameChanged(name)
                destination = File(downloadsDir, name)
                tempFile = File(downloadsDir, "$name.part")
                partial.key = null
                knownIdentity = null
                pendingFreshVerification = null
            }
            fun switchToFreePartialName(keepCurrentPartial: Boolean) {
                val oldPath = tempFile.toPath()
                val kept = if (
                    keepCurrentPartial &&
                    Files.exists(oldPath, java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                    partial.proven(oldPath)
                ) {
                    partial.key?.let { key ->
                        KeptPartialFile(
                            fileName = tempFile.name,
                            partialFileKey = key,
                            locationId = location.id,
                        )
                    }
                } else {
                    null
                }
                if (kept != null && keptPartials.none { it.partialFileKey == kept.partialFileKey }) {
                    keptPartials += kept
                }
                val reserved = (keptPartials.map { it.fileName } + tempFile.name).toSet()
                val newPartialName = freePartialFileName(downloadsDir.toPath(), request.destinationFileName, reserved)
                partial.key = null
                tempFile = File(downloadsDir, newPartialName)
                knownIdentity = null
                pendingFreshVerification = null
                val nextSuperseded = if (kept != null && request.item.supersededPartials.none { it.partialFileKey == kept.partialFileKey }) {
                    request.item.supersededPartials + kept
                } else {
                    request.item.supersededPartials
                }
                request = request.copy(
                    item = request.item.copy(
                        partialFileKey = null,
                        partialFileName = newPartialName,
                        downloadedBytes = 0L,
                        totalBytes = null,
                        sourceETag = null,
                        sourceLastModified = null,
                        supersededPartials = nextSuperseded,
                        pendingLinkVerification = false,
                    ),
                )
                request.onSwitchedToNewPartial(newPartialName, kept)
            }
            // A partial file from before identities were recorded is adopted once, only when it is provably this
            // download's (see legacyPartialKey); adoption records its identity and changes nothing else.
            if (partial.key == null && request.item.partialFileName == null && Files.exists(tempFile.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                val profileId = com.nuvio.app.features.profiles.ProfileRepository.activeProfileId
                runCatching { legacyPartialKey(request.item, profileId, tempFile.toPath(), folders.locations, RepositoryDownloadsHooks.allRecords()) }
                    .getOrNull()?.let { key ->
                        partial.key = key
                        request.onPartialCreated(key)
                    }
            }
            if (Files.exists(tempFile.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) && !partial.proven(tempFile.toPath())) {
                if (request.item.partialFileName == null) {
                    takeFreeName()
                } else {
                    switchToFreePartialName(keepCurrentPartial = false)
                }
            }

            // Subtitles are tried now, beside the transfer, so that a partly watched file has them.
            // What cannot be fetched now is tried again when the file is done (DownloadCompanions).
            if (DownloadSubtitles.hasSources(request.item)) launch {
                runCatching { withTimeoutOrNull(StartSubtitlesTimeoutMs) { DownloadSubtitles.prepare(request.item, destination.toURI().toString()) } }
                    .onFailure { if (it is CancellationException) throw it }
            }

            // Dropped connections are retried in place (resuming from the .part file) with backoff.
            // The retry budget resets whenever an attempt makes progress, so long downloads survive
            // periodic disconnects and only fail after repeated attempts that receive nothing while
            // the internet can be reached. Without internet the download waits for it to come back.
            val retries = DownloadRetries(isOffline, waitBeforeRetry)
            var digestReplacements = 0
            val refreshBudget = LinkRefreshBudget(
                maxWithoutProgress = maxLinkRefreshesWithoutProgress,
                maxTotal = maxTotalLinkRefreshes,
                initialBytes = tempFile.partialLength(),
                wait = waitBeforeRetry,
            )
            while (true) {
                currentCoroutineContext().ensureActive()
                val bytesBeforeAttempt = tempFile.partialLength()
                refreshBudget.noteBytesWritten(bytesBeforeAttempt)
                try {
                    // One transfer from the current source. A torrent download reads the file from the
                    // local engine, through the same checks as any other source.
                    suspend fun transferFrom(current: DownloadPlatformRequest): Transferred = transferToTempFile(
                        request = current,
                        tempFile = tempFile,
                        onProgress = onProgress,
                        partial = partial,
                        verifyBeforeJoin = pendingFreshVerification,
                        onIdentityObserved = { observed ->
                            val merged = SourceFileIdentity(
                                totalBytes = observed.totalBytes?.takeIf { it > 0L } ?: knownIdentity?.totalBytes,
                                eTag = observed.eTag ?: knownIdentity?.eTag,
                                lastModified = observed.lastModified ?: knownIdentity?.lastModified,
                            )
                            knownIdentity = merged
                            request = request.copy(
                                item = request.item.copy(
                                    totalBytes = merged.totalBytes ?: request.item.totalBytes,
                                    sourceETag = merged.eTag ?: request.item.sourceETag,
                                    sourceLastModified = merged.lastModified ?: request.item.sourceLastModified,
                                ),
                            )
                            request.onSourceIdentityObserved(merged.totalBytes, merged.eTag, merged.lastModified)
                        },
                        onJoinVerified = {
                            pendingFreshVerification = null
                            request = request.copy(item = request.item.copy(pendingLinkVerification = false))
                        },
                    )
                    val transfer = try {
                        val torrent = request.item.torrentSource
                        if (torrent == null) {
                            transferFrom(request)
                        } else {
                            // The engine opens the stream again by itself only after a dropped stream that made
                            // progress. Every other stop is handed back here, to be handled as for any source.
                            val attempt = transferFromTorrentStream(request.item, torrent, tempFile::partialLength) { streamUrl ->
                                try {
                                    EngineAttempt.Done(
                                        transferFrom(request.copy(item = request.item.copy(sourceUrl = streamUrl, sourceHeaders = emptyMap()))),
                                    )
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Throwable) {
                                    if (error.isDroppedEngineStream()) throw error
                                    EngineAttempt.Stopped(error)
                                }
                            }
                            when (attempt) {
                                is EngineAttempt.Done -> attempt.transfer
                                is EngineAttempt.Stopped -> throw attempt.error
                            }
                        }
                    } catch (_: PartialNotOurs) {
                        if (request.item.partialFileName == null) {
                            takeFreeName()
                        } else {
                            switchToFreePartialName(keepCurrentPartial = false)
                        }
                        refreshBudget.recordPartialSwitched()
                        continue
                    } catch (_: RefreshNeedsNewPartial) {
                        switchToFreePartialName(keepCurrentPartial = true)
                        refreshBudget.recordPartialSwitched()
                        continue
                    } catch (_: NeedsReplacementPartial) {
                        switchToFreePartialName(keepCurrentPartial = true)
                        refreshBudget.recordPartialSwitched()
                        continue
                    }
                    val totalBytes = transfer.totalBytes
                    if (transfer.digestMatched == false) {
                        // Not the body the server said it sent. The partial stays, and one fresh partial is tried.
                        // A second mismatch keeps both files and stops.
                        if (digestReplacements >= 1) {
                            error(runBlocking { getString(Res.string.downloads_error_file_checksum) })
                        }
                        digestReplacements++
                        switchToFreePartialName(keepCurrentPartial = true)
                        refreshBudget.recordPartialSwitched()
                        continue
                    }
                    if (transfer.digestMatched == true) request.onDigestVerified()

                    // From here the file is published: a pause that came first keeps the partial file, and
                    // none that comes after may stop the transfer (publishing removes the partial file).
                    currentCoroutineContext().ensureActive()
                    if (!request.mayPublish()) {
                        onPaused()
                        return@launch
                    }

                    var rememberedUri: String? = null
                    var rememberedKey: String? = null
                    try {
                        // Reported finished only once the file is on disk under its final name, which never replaces
                        // a file this download did not create (a taken name gets " (2)", " (3)", ...).
                        val published = try {
                            publishDurably(tempFile.toPath(), destination.toPath(), retirePartial = folders::moveToTrash, beforeRemovingPartial = { path ->
                                val key = rememberPublishedFile(path)
                                val uri = path.toFile().toURI().toString()
                                rememberedUri = uri
                                rememberedKey = key
                                request.onPublished(uri, Files.size(path), key)
                            }).toFile()
                        } catch (_: DownloadNotDurable) {
                            // The partial file keeps its name: the download is not finished and goes on from it.
                            onFailure(runBlocking { getString(Res.string.downloads_error_not_durable) })
                            return@launch
                        }

                        val finalSize = published.length()
                        // Remembered, so that a file found bad right after this can be removed only while it is still this one.
                        val uri = published.toURI().toString()
                        rememberedUri = uri
                        rememberedKey = rememberPublishedFile(published.toPath())
                        onSuccess(uri, totalBytes ?: finalSize)
                        retireAcceptedPartials()
                        return@launch
                    } finally {
                        val uri = rememberedUri
                        if (uri != null) {
                            val key = rememberedKey
                            if (key != null) publishedKeys.remove(uri, key) else publishedKeys.remove(uri)
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: TransferStoppedByLimit) {
                    request.limits?.onStopped?.invoke(error.reason)
                    return@launch
                } catch (error: ExpiredDownloadLinkException) {
                    // A torrent download's address is the local engine's: there is no fresh link to fetch for it.
                    val refresher = request.refreshSourceLink.takeIf { request.item.torrentSource == null }
                    if (refresher == null || !refreshBudget.tryAcquireAttempt(tempFile.partialLength())) {
                        onFailure("Download failed with HTTP ${error.statusCode}")
                        return@launch
                    }
                    when (val refreshed = refresher(request.item)) {
                        is SourceLinkRefreshResult.Refreshed -> {
                            currentCoroutineContext().ensureActive()
                            val link = refreshed.link
                            val needsVerification = tempFile.partialLength() > 0L
                            request = request.copy(
                                item = request.item.copy(
                                    sourceUrl = link.url,
                                    sourceHeaders = link.requestHeaders,
                                    sourceResponseHeaders = link.responseHeaders,
                                    sourceFilename = link.filename ?: request.item.sourceFilename,
                                    sourceFileSizeBytes = link.videoSize?.takeIf { it > 0L } ?: request.item.sourceFileSizeBytes,
                                    pendingLinkVerification = needsVerification,
                                ),
                            )
                            request.onSourceRefreshed(link, needsVerification)
                            if (needsVerification) {
                                pendingFreshVerification = knownIdentity ?: SourceFileIdentity(null, null, null)
                            }
                        }
                        SourceLinkRefreshResult.Unavailable -> {
                            onFailure("Download failed with HTTP ${error.statusCode}")
                            return@launch
                        }
                        is SourceLinkRefreshResult.Failed -> {
                            currentCoroutineContext().ensureActive()
                            if (isOffline()) refreshBudget.refundUnreachableAttempt()
                            if (!retries.awaitNextAttempt(madeProgress = false)) {
                                onFailure("Download failed with HTTP ${error.statusCode}")
                                return@launch
                            }
                        }
                    }
                } catch (error: IOException) {
                    if (error is com.nuvio.app.core.network.NetworkPolicyException) {
                        onFailure(error.message.orEmpty())
                        return@launch
                    }
                    // A full disk is still full after a wait, so it is not tried again.
                    if (classifyDownloadFailure(error.message.orEmpty()) == DownloadFailureKind.NotEnoughSpace) {
                        onFailure(runBlocking { getString(Res.string.downloads_error_not_enough_space) })
                        return@launch
                    }
                    // A network that blocks downloads fails them like this; enough of it makes downloads wait.
                    transferFailureKind(error)?.let { kind -> reportTransferFailure(request.sourceUrl, kind) }
                    if (!retries.awaitNextAttempt(madeProgress = tempFile.partialLength() > bytesBeforeAttempt)) {
                        onFailure(error.message?.takeIf { it.isNotBlank() && it != "closed" } ?: "Connection lost")
                        return@launch
                    }
                } catch (error: Throwable) {
                    transferFailureKind(error)?.let { kind -> reportTransferFailure(request.sourceUrl, kind) }
                    onFailure(error.message ?: "Download failed")
                    return@launch
                }
            }
            } finally {
                // Only now, with the file closed, can anything else write or move it.
                WriterTokens.release(request.item.id)
                request.onFinished()
            }
        }.invokeOnCompletion { error ->
            // A pause at any point, a wait between attempts included, is reported once, after the file is closed.
            if (error is CancellationException) onPaused()
        }

        return handle
    }

    /** The identity of each file this downloader published in this run, by address. */
    private val publishedKeys = java.util.concurrent.ConcurrentHashMap<String, String>()

    internal fun rememberPublishedFile(path: java.nio.file.Path): String? =
        DownloadMover.identityOf(path)?.also { publishedKeys[path.toFile().toURI().toString()] = it }

    /** Uses the saved identity after a restart, or this run's publication identity for older records. */
    fun removeJustPublished(localFileUri: String, fileKey: String? = null): Boolean =
        removeJustPublished(localFileUri, fileKey, DownloadsTrash::moveToTrash)

    internal fun removeJustPublished(localFileUri: String, move: (java.nio.file.Path) -> Boolean): Boolean =
        removeJustPublished(localFileUri, null, move)

    internal fun removeJustPublished(localFileUri: String, fileKey: String?, move: (java.nio.file.Path) -> Boolean): Boolean {
        val path = localFileUri.toLocalFileOrNull()?.toPath() ?: return false
        val uri = path.toFile().toURI().toString()
        val key = fileKey ?: publishedKeys[uri] ?: return false
        val moved = trashPublishedFile(path, key, move)
        if (moved) publishedKeys.remove(uri, key)
        return moved
    }

    actual fun removeFile(localFileUri: String?): Boolean {
        if (localFileUri.isNullOrBlank()) return false
        // A path that cannot be read is not sent anywhere.
        localFileUri.toLocalFileOrNull() ?: return false
        val send = trashRemovedFile ?: DownloadsTrash::moveAway
        return runCatching { send(localFileUri) }.getOrDefault(false)
    }

    actual fun removePartialFile(destinationFileName: String): Boolean {
        // Without a record to say where, only the app's own folder: never a file of that name elsewhere.
        // Subtitles saved at the start of a download that never became a file go with it. Never when the file exists.
        val video = fileInAppDownloads(destinationFileName) ?: return false
        if (!video.exists()) runCatching { DownloadSubtitleStorage(video.toURI().toString()).remove() }
        val item = DownloadsRepository.loadedProfile()?.let {
            DownloadsRepository.uiState.value.items.firstOrNull { candidate -> candidate.fileName == destinationFileName }
        }
        if (item != null) {
            DownloadFolders.controller.removePartialOf(item)?.let { return it }
            return retirePartial(item)
        }
        // No record can prove this partial. Leave it where it is.
        val partial = fileInAppDownloads("$destinationFileName.part") ?: return false
        return !partial.exists()
    }

    /**
     * Moves this download's partial files in the app's own folder to the Trash.
     * A partial moves only when it is still the file the download recorded and no other download owns it.
     * Nothing is deleted.
     */
    actual fun retirePartial(item: DownloadItem): Boolean {
        val folder = appDownloadsDir.toPath().toAbsolutePath().normalize()
        val targets = buildList {
            add(item.activePartialFileName to item.partialFileKey)
            item.supersededPartials.forEach { kept ->
                if (kept.locationId == null || kept.locationId == DownloadLocations.AppId) {
                    add(kept.fileName to kept.partialFileKey)
                }
            }
        }
        var allOut = true
        for ((name, key) in targets) {
            val partial = pathInFolder(folder, name)
            if (partial == null || !trashOwnedAppPartial(item, partial, key)) allOut = false
        }
        pathInFolder(folder, item.fileName)?.let { video ->
            if (!Files.exists(video, LinkOption.NOFOLLOW_LINKS)) {
                runCatching { DownloadSubtitleStorage(video.toUri().toString()).remove() }
            }
        }
        return allOut
    }

    actual fun retireSupersededPartials(item: DownloadItem): Set<String> {
        if (item.supersededPartials.isEmpty()) return emptySet()
        val folders = DesktopDownloads.folders
        val fallbackDir = folders.locations.locationOfRecord(item.locationId, item.localFileUri).path
        return retireKeptPartials(
            keptPartials = item.supersededPartials,
            fallbackDir = fallbackDir,
            downloadId = item.id,
            folders = folders,
            trashPartial = trashPartial ?: folders::moveToTrash,
        )
    }

    private fun trashOwnedAppPartial(item: DownloadItem, path: Path, expectedKey: String?): Boolean {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
        if (Files.isSymbolicLink(path)) return false
        if (expectedKey == null || !DownloadMover.sameIdentity(DownloadMover.identityOf(path), expectedKey)) return false
        val records = RepositoryDownloadsHooks.allRecords() ?: return false
        val ownership = DownloadOwnership(DesktopDownloads.folders.locations, records)
        val profileId = RepositoryDownloadsHooks.profileId()
        if (ownership.otherOwner(profileId, item.id, path) != null) return false
        val sidecar = path.resolveSibling(DownloadSidecarFiles.sidecarFolderName(path.fileName.toString()))
        if (ownership.otherOwner(profileId, item.id, sidecar) != null) return false
        val send = trashPartialFile ?: DownloadsTrash::moveToTrash
        return runCatching { send(path) }.getOrDefault(false) && !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
    }

    private fun fileInAppDownloads(name: String): File? = pathInFolder(appDownloadsDir.toPath(), name)?.toFile()

    private fun pathInFolder(folder: Path, name: String): Path? {
        if (name.isBlank() || name == "." || name == ".." || '/' in name || '\\' in name) return null
        val directory = folder.toAbsolutePath().normalize()
        val path = directory.resolve(name).normalize()
        if (path.parent != directory) return null
        return path
    }

    /** The recorded address when a file is there. Never a file found by its name instead. */
    actual fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String): String? {
        localFileUri
            ?.toLocalFileOrNull()
            ?.takeIf { it.isFile }
            ?.let { return it.toURI().toString() }
        return (DesktopDownloads.folders.locations.locate(null, localFileUri, "") as? FileLookup.Found)?.uri
    }

    actual fun openDownloadsDirectory(): Boolean {
        val folders = DesktopDownloads.folders
        val defaultLocation = folders.locations.defaultLocation()
        val directory = if (folders.locations.availability(defaultLocation) == FolderAvailability.Available) {
            defaultLocation.path.also { runCatching { it.createDirectories() } }.toFile()
        } else {
            appDownloadsDir
        }
        val desktop = runCatching { Desktop.getDesktop() }.getOrNull()

        if (desktop != null && Desktop.isDesktopSupported() && desktop.isSupported(Desktop.Action.OPEN)) {
            val opened = runCatching { desktop.open(directory) }.isSuccess
            if (opened) return true
        }

        return openDirectoryWithPlatformCommand(directory)
    }

    internal class Transferred(
        val totalBytes: Long?,
        /** Whether the body matched the digest the server sent. Null when there was none to compare. */
        val digestMatched: Boolean?,
    )

    /**
     * Downloads into [tempFile], resuming from its current length when possible. Reports the total
     * size if known. A digest the server sent with the body is compared with what was written, but
     * only for a body that was received whole in this transfer: a transfer that resumed a partial
     * file saw only part of the body, so its digest is not checked.
     */
    internal suspend fun transferToTempFile(
        request: DownloadPlatformRequest,
        tempFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
        limiter: DownloadSpeedLimiter = DownloadBandwidth.limiter.also { DownloadBandwidth.applyStoredLimit() },
        /** Which partial file is this transfer's own. Callers that made the file themselves may trust it. */
        partial: OwnedPartial = OwnedPartial.trustingCaller(),
        verifyBeforeJoin: SourceFileIdentity? = null,
        onIdentityObserved: (SourceFileIdentity) -> Unit = {},
        onJoinVerified: () -> Unit = {},
    ): Transferred = coroutineScope {
        if (Files.exists(tempFile.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) && !partial.proven(tempFile.toPath())) throw PartialNotOurs()

        var resumeFromBytes = tempFile.partialLength()
        val needsIdentityVerification = verifyBeforeJoin != null && resumeFromBytes > 0L
        var verifiedETag = verifyBeforeJoin?.eTag
        var verifiedLastModified = verifyBeforeJoin?.lastModified
        var chunksVerified = false
        if (needsIdentityVerification) {
            val expectedTotal = verifyBeforeJoin?.totalBytes?.takeIf { it > 0L } ?: throw RefreshNeedsNewPartial()
            if (verifiedETag == null && verifiedLastModified == null) {
                val chunkIdentity = verifyChunksMatchPartial(
                    request = request,
                    tempFile = tempFile,
                    partial = partial,
                    resumeFromBytes = resumeFromBytes,
                    expectedTotalBytes = expectedTotal,
                    expectedETag = null,
                    expectedLastModified = null,
                )
                chunksVerified = true
                verifiedETag = chunkIdentity.eTag
                verifiedLastModified = chunkIdentity.lastModified
            }
        }

        var attemptedRangeRequest = resumeFromBytes > 0L
        var opened = try {
            openValidatedBody(request, rangeStart = if (attemptedRangeRequest) resumeFromBytes else null)
        } catch (rangeError: RangeNotSatisfiableException) {
            if (!attemptedRangeRequest) error("Download failed with HTTP 416")
            if (needsIdentityVerification) throw RefreshNeedsNewPartial()
            if (!partial.proven(tempFile.toPath())) throw PartialNotOurs()
            throw NeedsReplacementPartial()
        }

        val active = AtomicBoolean(true)
        val activeResponse = AtomicReference(opened.response)
        val cancelConnection = launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { if (active.get()) activeResponse.get().cancel() }
        }
        try {
        if (needsIdentityVerification) {
            val expectedTotal = verifyBeforeJoin!!.totalBytes!!
            val crHeader = opened.response.header("Content-Range")
            val contentRange = parseContentRange(crHeader)
            val candidateTotal = resolveTotalBytes(
                startingBytes = resumeFromBytes,
                isPartialResume = opened.statusCode == 206,
                contentRangeHeader = crHeader,
                contentLength = opened.response.header("Content-Length")?.toLongOrNull(),
            )
            if (opened.statusCode != 206 || contentRange == null || contentRange.start != resumeFromBytes || candidateTotal != expectedTotal) {
                opened.close()
                throw RefreshNeedsNewPartial()
            }
            when (
                compareValidators(
                    expectedETag = verifiedETag,
                    actualETag = opened.eTag,
                    expectedLastModified = verifiedLastModified,
                    actualLastModified = opened.lastModified,
                )
            ) {
                ValidatorVerdict.Matched -> Unit
                ValidatorVerdict.Conflict -> {
                    opened.close()
                    throw RefreshNeedsNewPartial()
                }
                ValidatorVerdict.NeedsChunkVerification -> {
                    if (!chunksVerified) {
                        opened.close()
                        val chunkIdentity = verifyChunksMatchPartial(
                            request = request,
                            tempFile = tempFile,
                            partial = partial,
                            resumeFromBytes = resumeFromBytes,
                            expectedTotalBytes = expectedTotal,
                            expectedETag = verifiedETag,
                            expectedLastModified = verifiedLastModified,
                        )
                        verifiedETag = verifiedETag ?: chunkIdentity.eTag ?: opened.eTag
                        verifiedLastModified = verifiedLastModified ?: chunkIdentity.lastModified ?: opened.lastModified

                        val reOpened = try {
                            openValidatedBody(request, rangeStart = resumeFromBytes)
                        } catch (_: RangeNotSatisfiableException) {
                            throw RefreshNeedsNewPartial()
                        }
                        activeResponse.set(reOpened.response)
                        val reCrHeader = reOpened.response.header("Content-Range")
                        val reCr = parseContentRange(reCrHeader)
                        val reTotal = resolveTotalBytes(
                            startingBytes = resumeFromBytes,
                            isPartialResume = reOpened.statusCode == 206,
                            contentRangeHeader = reCrHeader,
                            contentLength = reOpened.response.header("Content-Length")?.toLongOrNull(),
                        )
                        val reConflict = compareValidators(
                            expectedETag = verifiedETag,
                            actualETag = reOpened.eTag,
                            expectedLastModified = verifiedLastModified,
                            actualLastModified = reOpened.lastModified,
                        ) == ValidatorVerdict.Conflict
                        if (reOpened.statusCode != 206 || reCr == null || reCr.start != resumeFromBytes || reTotal != expectedTotal || reConflict) {
                            reOpened.close()
                            throw RefreshNeedsNewPartial()
                        }
                        opened = reOpened
                    }
                }
            }
        }

        val response = opened.response
        val statusCode = opened.statusCode
        val body = opened.body

        // A range answer that does not start at the byte that was asked for cannot be joined to the
        // partial: it is treated like a server that ignored the range request.
        val isPartialResume = attemptedRangeRequest && statusCode == 206 && resumeFromBytes > 0L &&
            response.contentRange()?.start == resumeFromBytes
        val appendToTemp = isPartialResume
        val startingBytes = if (appendToTemp) resumeFromBytes else 0L
        // A server that ignores a range request cannot continue this partial. The file stays where it
        // is; the caller starts a separate replacement and retires this one only after that is accepted.
        if (!appendToTemp && tempFile.exists()) {
            opened.close()
            if (!partial.proven(tempFile.toPath())) throw PartialNotOurs()
            throw NeedsReplacementPartial()
        }
        // A full request answered with a byte range is usable only when the range starts at the first
        // byte and states the total size. The body may then not run past the end of that range.
        val freshRangeEndExclusive = if (statusCode == 206 && resumeFromBytes == 0L) {
            val range = response.contentRange()
            if (range == null || range.start != 0L || range.total == null) {
                opened.close()
                error("Download server returned an unusable byte range for a full request")
            }
            range.end + 1L
        } else {
            null
        }

        val totalBytes = resolveTotalBytes(
            startingBytes = startingBytes,
            isPartialResume = isPartialResume,
            contentRangeHeader = response.header("Content-Range"),
            contentLength = response.header("Content-Length")?.toLongOrNull(),
        )
        var downloadedBytes = startingBytes
        val traffic = DownloadTraffic.app
        val reporter = ThrottledProgress(progressIntervalMs, System::nanoTime) { bytes -> onProgress(bytes, totalBytes) }
        val limits = request.limits
        onIdentityObserved(SourceFileIdentity(totalBytes = totalBytes, eTag = opened.eTag, lastModified = opened.lastModified))
        onJoinVerified()
        // The partial exists before the announced size is reported, so a rejection can move it to the
        // Trash. Nothing of the body is written yet. A download that is not checked for size is unchanged.
        var createdBeforeReport = false
        if (request.item.stopIfFarTooLarge && !java.nio.file.Files.exists(tempFile.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            openPartial(tempFile.toPath(), append = false).close()
            partial.created(tempFile.toPath())
            createdBeforeReport = partial.key != null
        }
        // Judged before a storage hold. A file far above the chosen source fails, and the next source
        // is tried, instead of waiting for room that file was not going to use.
        onProgress(downloadedBytes, totalBytes)
        if (!currentCoroutineContext().isActive) {
            opened.close()
            currentCoroutineContext().ensureActive()
        }
        val free = freeBytesFor(request.item)
        // Checked before anything of the body is written: a file that is announced as too large for
        // the storage limits or free-space floor waits instead of failing.
        limits?.stopBeforeBody(downloadedBytes, totalBytes, free)?.let { reason ->
            opened.close()
            throw TransferStoppedByLimit(reason)
        }
        // Checked before anything of the body is written, for every download: a file announced as
        // larger than the room on the disk fails with a plain message instead of a system error.
        if (totalBytes != null && free != null && totalBytes - startingBytes > free) {
            opened.close()
            error(runBlocking { getString(Res.string.downloads_error_not_enough_space) })
        }
        val expectedDigest = if (statusCode == 200 && !appendToTemp) {
            expectedBodyDigest { name -> response.header(name) }
        } else {
            null
        }
        val digest = expectedDigest?.let { runCatching { MessageDigest.getInstance(it.algorithm) }.getOrNull() }

        body.use { input ->
            coroutineScope {
                // A connection that goes silent never ends the read by itself. Closing the body
                // ends it, and the transfer is then tried again like any other dropped connection.
                val lastReadAtNanos = AtomicLong(System.nanoTime())
                val stalled = AtomicBoolean(false)
                val reading = AtomicBoolean(true)
                // Cancelling the transfer closes the underlying response stream before the outer
                // pushback stream, so a read blocked on a silent connection returns at once.
                val closer = launch {
                    try {
                        awaitCancellation()
                    } finally {
                        if (reading.get()) response.cancel()
                        runCatching { input.close() }
                    }
                }
                val stallWatch = launch {
                    val timeoutMs = stallTimeoutMs
                    while (true) {
                        delay((timeoutMs / 4).coerceAtLeast(1L))
                        if (System.nanoTime() - lastReadAtNanos.get() > timeoutMs * 1_000_000L) {
                            stalled.set(true)
                            response.cancel()
                            runCatching { input.close() }
                            break
                        }
                    }
                }
                // Counted as a running transfer only while the body is read; the finally below ends it.
                val trafficToken = traffic.begin(endpointOf(request.sourceUrl))
                try {
                    openPartial(tempFile.toPath(), appendToTemp || createdBeforeReport).also {
                        if (!appendToTemp && !createdBeforeReport) partial.created(tempFile.toPath())
                    }.use { output ->
                        val buffer = ByteArray(ReadBufferBytes)
                        var nextLimitCheckAtBytes = downloadedBytes + LimitCheckIntervalBytes
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer, 0, readChunkSize(limiter.bytesPerSecond))
                            if (read <= 0) break
                            lastReadAtNanos.set(System.nanoTime())
                            if (freshRangeEndExclusive != null && read > freshRangeEndExclusive - downloadedBytes) {
                                throw IOException("Download server returned more bytes than its Content-Range")
                            }
                            output.write(buffer, 0, read)
                            traffic.add(read)
                            digest?.update(buffer, 0, read)
                            downloadedBytes += read.toLong()
                            reporter.offer(downloadedBytes)
                            limiter.throttle(read)
                            // Waiting for the speed limit is not a connection that went silent.
                            lastReadAtNanos.set(System.nanoTime())
                            // A body without an announced size, or one that is longer than announced, is
                            // caught here, as is free space that other writers used up meanwhile.
                            if (limits != null && downloadedBytes >= nextLimitCheckAtBytes) {
                                nextLimitCheckAtBytes = downloadedBytes + LimitCheckIntervalBytes
                                limits.stopFor(downloadedBytes, totalBytes, freeBytesFor(request.item))?.let { reason ->
                                    output.flush()
                                    throw TransferStoppedByLimit(reason)
                                }
                            }
                        }
                        output.flush()
                    }
                } catch (error: IOException) {
                    // A read that ended because the transfer was cancelled is a cancellation, not a dropped connection.
                    currentCoroutineContext().ensureActive()
                    throw if (stalled.get()) IOException("Connection stalled") else error
                } finally {
                    traffic.end(trafficToken)
                    reading.set(false)
                    stallWatch.cancel()
                    closer.cancel()
                    // The last value is always reported, whether the transfer ended, failed or was stopped.
                    reporter.flush(downloadedBytes)
                }
                if (stalled.get()) throw IOException("Connection stalled")
            }
        }

        // A server that ends the stream early would otherwise leave a truncated file marked as completed.
        if (totalBytes != null && downloadedBytes < totalBytes) {
            throw IOException("Connection closed after $downloadedBytes of $totalBytes bytes")
        }
        Transferred(
            totalBytes = totalBytes,
            digestMatched = if (digest != null && expectedDigest != null) digest.digest().contentEquals(expectedDigest.value) else null,
        )
        } finally {
            active.set(false)
            cancelConnection.cancel()
            activeResponse.get().close()
        }
    }

    private suspend fun openValidatedBody(
        request: DownloadPlatformRequest,
        rangeStart: Long?,
        rangeEnd: Long? = null,
    ): ValidatedHttpBody {
        val response = sendDownloadRequest(request, rangeStart, rangeEnd)
        val statusCode = response.code
        if (statusCode == 403 || statusCode == 404 || statusCode == 410) {
            response.close()
            throw ExpiredDownloadLinkException(statusCode)
        }
        if (statusCode == 416) {
            val contentRange = response.header("Content-Range")
            response.close()
            throw RangeNotSatisfiableException(contentRange)
        }
        if (statusCode !in 200..299) {
            response.close()
            if (statusCode == 408 || statusCode == 429 || statusCode in 500..599) {
                throw IOException("Download failed with HTTP $statusCode")
            }
            error("Download failed with HTTP $statusCode")
        }
        // A web page where a video was asked for: a sign-in page of the network, usually. Its label is read, and
        // its first bytes, since a portal may send it unlabelled or labelled as a file. Nothing of it is written
        // and the partial file is left as it is; the transfer is tried again like a dropped connection.
        // The first bytes are read and pushed back, so the reads that follow come straight from the connection as before.
        val raw = response.body?.byteStream() ?: run {
            response.close()
            throw IOException("Empty response body")
        }
        val body = java.io.PushbackInputStream(raw, SniffBytes)
        val isPage = try {
            isWebPage(response.header("Content-Type")) ||
                startsLikeWebPage(peekHead(body) { response.cancel(); runCatching { raw.close() } })
        } catch (error: Throwable) {
            runCatching { response.close() }
            runCatching { raw.close() }
            runCatching { body.close() }
            throw error
        }
        if (isPage) {
            runCatching { response.close() }
            runCatching { raw.close() }
            runCatching { body.close() }
            throw PageInsteadOfFile()
        }
        return ValidatedHttpBody(
            response = response,
            statusCode = statusCode,
            body = body,
            eTag = normalizeStrongETag(response.header("ETag")),
            lastModified = normalizeLastModified(response.header("Last-Modified")),
        )
    }

    private suspend fun verifyChunksMatchPartial(
        request: DownloadPlatformRequest,
        tempFile: File,
        partial: OwnedPartial,
        resumeFromBytes: Long,
        expectedTotalBytes: Long,
        expectedETag: String?,
        expectedLastModified: String?,
    ): SourceFileIdentity {
        val firstLen = minOf(resumeFromBytes, VerifyChunkBytes).toInt()
        val firstIdentity = verifySingleChunkMatch(
            request = request,
            tempFile = tempFile,
            partial = partial,
            offset = 0L,
            length = firstLen,
            allowFull200AtStart = true,
            expectedTotalBytes = expectedTotalBytes,
            expectedETag = expectedETag,
            expectedLastModified = expectedLastModified,
        )
        val combinedETag = expectedETag ?: firstIdentity.eTag
        val combinedLastMod = expectedLastModified ?: firstIdentity.lastModified
        val lastLen = minOf(resumeFromBytes, VerifyChunkBytes).toInt()
        val lastOffset = resumeFromBytes - lastLen
        if (lastOffset > 0L) {
            val lastIdentity = verifySingleChunkMatch(
                request = request,
                tempFile = tempFile,
                partial = partial,
                offset = lastOffset,
                length = lastLen,
                allowFull200AtStart = false,
                expectedTotalBytes = expectedTotalBytes,
                expectedETag = combinedETag,
                expectedLastModified = combinedLastMod,
            )
            return SourceFileIdentity(
                totalBytes = expectedTotalBytes,
                eTag = combinedETag ?: lastIdentity.eTag,
                lastModified = combinedLastMod ?: lastIdentity.lastModified,
            )
        }
        return SourceFileIdentity(
            totalBytes = expectedTotalBytes,
            eTag = combinedETag,
            lastModified = combinedLastMod,
        )
    }

    private suspend fun verifySingleChunkMatch(
        request: DownloadPlatformRequest,
        tempFile: File,
        partial: OwnedPartial,
        offset: Long,
        length: Int,
        allowFull200AtStart: Boolean,
        expectedTotalBytes: Long,
        expectedETag: String?,
        expectedLastModified: String?,
    ): SourceFileIdentity {
        val expectedBytes = readPartialSlice(tempFile, partial, offset, length)
        val opened = try {
            openValidatedBody(request, rangeStart = offset, rangeEnd = offset + length - 1L)
        } catch (_: RangeNotSatisfiableException) {
            throw RefreshNeedsNewPartial()
        }
        opened.use {
            val input = opened.body
            if (compareValidators(expectedETag, opened.eTag, expectedLastModified, opened.lastModified) == ValidatorVerdict.Conflict) {
                throw RefreshNeedsNewPartial()
            }
            val crHeader = opened.response.header("Content-Range")
            val cl = opened.response.header("Content-Length")?.toLongOrNull()
            when (opened.statusCode) {
                206 -> {
                    val cr = parseContentRange(crHeader) ?: throw RefreshNeedsNewPartial()
                    if (cr.start != offset || cr.total != expectedTotalBytes) throw RefreshNeedsNewPartial()
                    if (cl != null && cl != length.toLong()) throw RefreshNeedsNewPartial()
                }
                200 -> {
                    if (!allowFull200AtStart || offset != 0L) throw RefreshNeedsNewPartial()
                    if (cl != null && cl != expectedTotalBytes) throw RefreshNeedsNewPartial()
                }
                else -> throw RefreshNeedsNewPartial()
            }
            val remoteBytes = readExactWithStallGuard(input, length, stallTimeoutMs) {
                opened.response.close()
            }
            if (!remoteBytes.contentEquals(expectedBytes)) {
                throw RefreshNeedsNewPartial()
            }
            return SourceFileIdentity(
                totalBytes = expectedTotalBytes,
                eTag = opened.eTag,
                lastModified = opened.lastModified,
            )
        }
    }

    private suspend fun sendDownloadRequest(
        request: DownloadPlatformRequest,
        rangeStart: Long?,
        rangeEnd: Long? = null,
    ): DownloadResponse {
        val builder = okhttp3.Request.Builder().url(request.sourceUrl).get()
        request.sourceHeaders.forEach { (key, value) ->
            if (key.isNotBlank() && value.isNotBlank()) builder.header(key, value)
        }
        // Downloads are byte ranges of the original representation.
        builder.header("Accept-Encoding", "identity")
        if (rangeStart != null && (rangeStart > 0L || rangeEnd != null)) {
            val endSpec = rangeEnd?.toString().orEmpty()
            builder.header("Range", "bytes=$rangeStart-$endSpec")
        }
        return kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val client = if (request.item.torrentSource != null && isLoopbackHostName(builder.build().url.host)) {
                engineDownloadHttpClient
            } else {
                desktopDownloadHttpClient
            }
            val call = client.newCall(builder.build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    continuation.resume(DownloadResponse(response, call)) { _, value, _ -> value.close() }
                }
            })
        }
    }
}

private class DownloadResponse(private val response: okhttp3.Response, private val call: okhttp3.Call) {
    val code: Int get() = response.code
    val body: okhttp3.ResponseBody? get() = response.body
    fun header(name: String): String? = response.header(name)
    fun cancel() = call.cancel()
    fun close() { call.cancel(); response.close() }
}

private const val DefaultMaxLinkRefreshesWithoutProgress = 3
private const val DefaultMaxTotalLinkRefreshes = 8
private const val VerifyChunkBytes = 64L * 1024

internal data class SourceFileIdentity(
    val totalBytes: Long?,
    val eTag: String?,
    val lastModified: String?,
)

internal class ExpiredDownloadLinkException(val statusCode: Int) : IOException("Download failed with HTTP $statusCode")

internal class RefreshNeedsNewPartial : IOException("Refreshed link is not provably the same file")

/** The partial file cannot be continued. It is kept, and a separate replacement is started. */
internal class NeedsReplacementPartial : IOException("The partial file cannot be continued")

private class RangeNotSatisfiableException(val contentRangeHeader: String?) : IOException("Download failed with HTTP 416")

private class ValidatedHttpBody(
    val response: DownloadResponse,
    val statusCode: Int,
    val body: java.io.PushbackInputStream,
    val eTag: String?,
    val lastModified: String?,
) : java.io.Closeable {
    override fun close() {
        runCatching { body.close() }
        response.close()
    }
}

private data class ContentRangeSpec(
    val start: Long,
    val end: Long?,
    val total: Long?,
)

private enum class ValidatorVerdict {
    Matched,
    Conflict,
    NeedsChunkVerification,
}

private class LinkRefreshBudget(
    private val maxWithoutProgress: Int,
    private val maxTotal: Int,
    initialBytes: Long,
    private val wait: suspend (delayMs: Long) -> Unit,
) {
    private var bytesAtLastProgress: Long = initialBytes
    private var refreshesWithoutProgress: Int = 0
    private var totalRefreshes: Int = 0

    fun recordPartialSwitched() {
        bytesAtLastProgress = 0L
    }

    fun noteBytesWritten(currentBytes: Long) {
        if (currentBytes > bytesAtLastProgress) {
            bytesAtLastProgress = currentBytes
            refreshesWithoutProgress = 0
        }
    }

    fun refundUnreachableAttempt() {
        if (totalRefreshes > 0) totalRefreshes--
        if (refreshesWithoutProgress > 0) refreshesWithoutProgress--
    }

    suspend fun tryAcquireAttempt(currentBytes: Long): Boolean {
        noteBytesWritten(currentBytes)
        if (totalRefreshes >= maxTotal || refreshesWithoutProgress >= maxWithoutProgress) {
            return false
        }
        val waitAttempt = refreshesWithoutProgress
        totalRefreshes++
        refreshesWithoutProgress++
        if (waitAttempt > 0) {
            wait(retryDelayMs(waitAttempt))
        }
        return true
    }
}

private fun compareValidators(
    expectedETag: String?,
    actualETag: String?,
    expectedLastModified: String?,
    actualLastModified: String?,
): ValidatorVerdict = when {
    expectedETag != null && actualETag != null ->
        if (expectedETag == actualETag) ValidatorVerdict.Matched else ValidatorVerdict.Conflict
    expectedLastModified != null && actualLastModified != null ->
        if (expectedLastModified == actualLastModified) ValidatorVerdict.Matched else ValidatorVerdict.Conflict
    else -> ValidatorVerdict.NeedsChunkVerification
}

internal fun normalizeStrongETag(value: String?): String? {
    val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (trimmed.startsWith("W/", ignoreCase = true)) return null
    return trimmed
}

internal fun normalizeLastModified(value: String?): String? =
    value?.trim()?.takeIf { it.isNotEmpty() }

private fun parseContentRange(headerValue: String?): ContentRangeSpec? {
    val value = headerValue?.trim().orEmpty()
    if (!value.startsWith("bytes", ignoreCase = true)) return null
    val spec = value.substring(5).trim()
    val slashIndex = spec.indexOf('/')
    if (slashIndex <= 0 || slashIndex == spec.lastIndex) return null
    val rangePart = spec.substring(0, slashIndex).trim()
    val totalPart = spec.substring(slashIndex + 1).trim()
    val dashIndex = rangePart.indexOf('-')
    if (dashIndex <= 0 || dashIndex == rangePart.lastIndex) return null
    val start = rangePart.substring(0, dashIndex).trim().toLongOrNull()?.takeIf { it >= 0L } ?: return null
    val end = rangePart.substring(dashIndex + 1).trim().toLongOrNull()?.takeIf { it >= start } ?: return null
    val total = if (totalPart == "*") null else totalPart.toLongOrNull()?.takeIf { it > 0L }
    return ContentRangeSpec(start = start, end = end, total = total)
}

private fun readPartialSlice(
    tempFile: File,
    partial: OwnedPartial,
    offset: Long,
    length: Int,
): ByteArray {
    val path = tempFile.toPath()
    if (!partial.proven(path)) throw PartialNotOurs()
    val data = ByteArray(length)
    try {
        java.nio.channels.FileChannel.open(
            path,
            java.nio.file.StandardOpenOption.READ,
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        ).use { channel ->
            val size = channel.size()
            if (size < offset + length) throw RefreshNeedsNewPartial()
            val buffer = java.nio.ByteBuffer.wrap(data)
            var position = offset
            while (buffer.hasRemaining()) {
                val read = channel.read(buffer, position)
                if (read <= 0) throw RefreshNeedsNewPartial()
                position += read
            }
        }
    } catch (_: java.nio.file.NoSuchFileException) {
        throw PartialNotOurs()
    }
    return data
}

private suspend fun readExactWithStallGuard(
    input: java.io.InputStream,
    expectedBytes: Int,
    stallTimeoutMs: Long,
    cancelCall: () -> Unit,
): ByteArray = coroutineScope {
    val lastReadAtNanos = AtomicLong(System.nanoTime())
    val stalled = AtomicBoolean(false)
    // The read holds the stream's lock. Closing it first waits out the socket. Cancel the call, then close.
    val closer = launch {
        try {
            awaitCancellation()
        } finally {
            runCatching { cancelCall() }
            runCatching { input.close() }
        }
    }
    val stallWatch = launch {
        while (true) {
            delay((stallTimeoutMs / 4).coerceAtLeast(1L))
            if (System.nanoTime() - lastReadAtNanos.get() > stallTimeoutMs * 1_000_000L) {
                stalled.set(true)
                runCatching { cancelCall() }
                runCatching { input.close() }
                break
            }
        }
    }
    val buffer = ByteArray(expectedBytes)
    var offset = 0
    try {
        while (offset < expectedBytes) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer, offset, expectedBytes - offset)
            if (read <= 0) break
            lastReadAtNanos.set(System.nanoTime())
            offset += read
        }
    } catch (error: IOException) {
        currentCoroutineContext().ensureActive()
        throw if (stalled.get()) IOException("Connection stalled") else error
    } finally {
        stallWatch.cancel()
        closer.cancel()
    }
    if (stalled.get()) throw IOException("Connection stalled")
    if (offset < expectedBytes) {
        throw IOException("Connection closed after $offset of $expectedBytes verified bytes")
    }
    buffer
}

internal fun freePartialFileName(
    folder: java.nio.file.Path,
    destinationFileName: String,
    reservedNames: Set<String> = emptySet(),
): String {
    val base = destinationFileName.substringBeforeLast('.', destinationFileName)
    val extension = destinationFileName.substringAfterLast('.', "").let {
        if (it.isEmpty() || it == destinationFileName) "" else ".$it"
    }
    for (n in 2..999) {
        val candidate = "$base ($n)$extension.part"
        if (candidate !in reservedNames && !Files.exists(folder.resolve(candidate), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return candidate
        }
    }
    throw IOException("No free partial name for $destinationFileName")
}

private fun retireKeptPartials(
    keptPartials: List<KeptPartialFile>,
    fallbackDir: java.nio.file.Path,
    downloadId: String,
    folders: DesktopDownloadFolders,
    trashPartial: (java.nio.file.Path) -> Boolean,
): Set<String> {
    if (keptPartials.isEmpty()) return emptySet()
    val repoLoaded = DownloadsRepository.loadedProfile() != null
    val allRecords = if (repoLoaded) RepositoryDownloadsHooks.allRecords() else null
    val ownership = allRecords?.let { DownloadOwnership(folders.locations, it) }
    val activeProfileId = com.nuvio.app.features.profiles.ProfileRepository.activeProfileId
    val retired = mutableSetOf<String>()
    keptPartials.forEach { kept ->
        val dir = if (kept.locationId != null) {
            val location = folders.locations.ownerOf(kept.locationId, null) ?: return@forEach
            if (folders.locations.availability(location) != FolderAvailability.Available) return@forEach
            location.path
        } else {
            fallbackDir
        }
        val path = dir.resolve(kept.fileName)
        if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            retired += kept.partialFileKey
            return@forEach
        }
        if (Files.isSymbolicLink(path)) return@forEach
        if (!DownloadMover.sameIdentity(DownloadMover.identityOf(path), kept.partialFileKey)) return@forEach
        if (repoLoaded && ownership == null) return@forEach
        if (ownership != null && ownership.otherOwner(activeProfileId, downloadId, path) != null) return@forEach
        if (runCatching { trashPartial(path) }.getOrDefault(false) && !Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            retired += kept.partialFileKey
        }
    }
    return retired
}

internal fun isPrivateNetworkAddress(address: InetAddress): Boolean =
    com.nuvio.app.core.network.isLocalDestination(address)

private fun openDirectoryWithPlatformCommand(directory: File): Boolean {
    val osName = System.getProperty("os.name").orEmpty().lowercase()
    val command = when {
        osName.contains("mac") -> listOf("open", directory.absolutePath)
        osName.contains("win") -> listOf("explorer", directory.absolutePath)
        else -> listOf("xdg-open", directory.absolutePath)
    }
    return runCatching { ProcessBuilder(command).start() }.isSuccess
}

/** A final file at the recorded address, with no partial name left, still needs the usual video checks. */
internal fun publishedDownloadToVerify(item: DownloadItem, destination: File, partial: File): File? {
    if (item.status != DownloadStatus.Downloading) return null
    val file = if (item.localFileUri != null) item.localFileUri.toLocalFileOrNull() ?: return null else destination
    val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
    return runCatching {
        if (!Files.notExists(partial.toPath(), nofollow) ||
            !Files.notExists(File(file.parentFile, "${file.name}.part").toPath(), nofollow) ||
            !Files.isRegularFile(file.toPath(), nofollow)
        ) return null
        val size = Files.size(file.toPath())
        val announced = item.totalBytes?.takeIf { it > 0 }
        if (size <= 0 || size < item.downloadedBytes || announced != null && size != announced) null else file
    }.getOrNull()
}

private class DesktopDownloadsTaskHandle(
    private val job: Job,
) : DownloadsTaskHandle {
    override fun cancel() {
        job.cancel()
    }

    override fun cancelAndWait(timeoutMs: Long): Boolean {
        job.cancel()
        return runBlocking { withTimeoutOrNull(timeoutMs) { job.children.toList().forEach { it.join() } } } != null
    }
}

/** How long a new transfer waits for a writer that was paused and is still closing its file. */
internal const val WriterWaitMs = 30_000L

/** The bytes read from the connection at a time. */
internal const val ReadBufferBytes = 256 * 1024

/** The least time between two reports of progress. */
internal const val ProgressIntervalMs = 250L

/**
 * Passes progress on at most once every [intervalMs], and the last value always, through [flush].
 * Without it every read would reach the stored list.
 */
internal class ThrottledProgress(
    private val intervalMs: Long,
    private val nanoTime: () -> Long,
    private val report: (Long) -> Unit,
) {
    private var lastReportedNanos = Long.MIN_VALUE
    private var lastReportedBytes = -1L

    fun offer(bytes: Long) {
        val now = nanoTime()
        if (lastReportedNanos == Long.MIN_VALUE || now - lastReportedNanos >= intervalMs * 1_000_000L) {
            lastReportedNanos = now
            lastReportedBytes = bytes
            report(bytes)
        }
    }

    fun flush(bytes: Long) {
        if (bytes != lastReportedBytes) {
            lastReportedBytes = bytes
            report(bytes)
        }
    }
}

/**
 * How much to read at a time. A low limit gets small reads, so that the wait for the limit is spread
 * over the transfer and not paid in one long pause after a large chunk.
 */
internal fun readChunkSize(limitBytesPerSecond: Long?): Int =
    if (limitBytesPerSecond == null) ReadBufferBytes
    else (limitBytesPerSecond / 10).coerceIn(4 * 1024L, ReadBufferBytes.toLong()).toInt()

private val UsePerLocationFreeSpace: () -> Long? = { null }

private class TransferStoppedByLimit(val reason: AutoDownloadStop) : RuntimeException()

private const val LimitCheckIntervalBytes = 256L * 1024

private fun File.partialLength(): Long =
    takeIf { it.exists() }?.length()?.coerceAtLeast(0L) ?: 0L

private fun String.toLocalFileOrNull(): File? =
    runCatching {
        if (startsWith("file:")) {
            File(URI(this))
        } else {
            File(this)
        }
    }.getOrNull()

private fun resolveTotalBytes(
    startingBytes: Long,
    isPartialResume: Boolean,
    contentRangeHeader: String?,
    contentLength: Long?,
): Long? {
    parseContentRangeTotal(contentRangeHeader)?.let { return it }
    val normalizedLength = contentLength?.takeIf { it > 0L } ?: return null
    return if (isPartialResume && startingBytes > 0L) {
        startingBytes + normalizedLength
    } else {
        normalizedLength
    }
}

private data class ContentRange(val start: Long, val end: Long, val total: Long?)

private val ContentRangePattern = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

private fun DownloadResponse.contentRange(): ContentRange? {
    val header = header("Content-Range")?.trim() ?: return null
    val (firstByte, lastByte, totalBytes) = ContentRangePattern.matchEntire(header)?.destructured ?: return null
    val start = firstByte.toLongOrNull() ?: return null
    val end = lastByte.toLongOrNull() ?: return null
    val total = if (totalBytes == "*") null else totalBytes.toLongOrNull() ?: return null
    if (end < start || (total != null && end >= total)) return null
    return ContentRange(start, end, total)
}

private fun parseContentRangeTotal(headerValue: String?): Long? {
    val value = headerValue?.trim().orEmpty()
    if (value.isBlank()) return null
    val slashIndex = value.lastIndexOf('/')
    if (slashIndex == -1 || slashIndex == value.lastIndex) return null
    val totalPart = value.substring(slashIndex + 1).trim()
    if (totalPart == "*") return null
    return totalPart.toLongOrNull()?.takeIf { it > 0L }
}

/** The finished file could not be confirmed on disk: the download is not marked finished and keeps its partial file. */
internal class DownloadNotDurable(message: String) : IOException(message)

/** Whether folders can be flushed here at all. Windows does not let a folder be opened for it. */
private val foldersCanBeFlushed = !System.getProperty("os.name").orEmpty().lowercase().contains("win")

/**
 * Gives the finished partial file [part] its final name, durably and without replacing anything:
 * 1. its contents are forced to disk;
 * 2. a hard link is made under the first free name (`name.ext`, then `name (2).ext`, ...), or, where links
 *    are not supported, a copy into a file created with create-new, forced; a copy that fails half way is
 *    removed while it is still the file this call created, so nothing piles up beside the partial file;
 * 3. the folder is flushed; when that fails, the new name is removed again (it is this call's own) and
 *    [DownloadNotDurable] is thrown with the partial file still under its name;
 * 4. only then is the owned partial sent to the Trash. A refused move leaves both files intact.
 *    The final name is returned.
 * Where the platform cannot flush folders at all (Windows), step 3 is skipped and completion rests on the
 * forced file contents.
 */
internal fun publishDurably(
    part: java.nio.file.Path,
    destination: java.nio.file.Path,
    flushFolder: (java.nio.file.Path) -> Boolean = { folder -> !foldersCanBeFlushed || DownloadMover.flushDirectory(folder) },
    link: (java.nio.file.Path, java.nio.file.Path) -> Unit = { name, existing -> Files.createLink(name, existing) },
    beforeRemovingPartial: (java.nio.file.Path) -> Boolean = { true },
    retirePartial: (java.nio.file.Path) -> Boolean = DownloadsTrash::moveToTrash,
    copy: (java.nio.channels.FileChannel, java.nio.channels.FileChannel) -> Unit = { input, out ->
        var position = 0L
        val size = input.size()
        while (position < size) position += input.transferTo(position, size - position, out)
    },
): java.nio.file.Path {
    val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
    java.nio.channels.FileChannel.open(part, java.nio.file.StandardOpenOption.WRITE, nofollow).use { it.force(true) }
    val partKey = DownloadMover.identityOf(part) ?: throw IOException("The partial file cannot be read")
    val name = destination.fileName.toString()
    val base = name.substringBeforeLast('.', name)
    val extension = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
    for (n in 1..999) {
        val candidate = if (n == 1) destination else destination.resolveSibling("$base ($n)$extension")
        val createdKey: String = try {
            link(candidate, part)
            partKey
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            continue
        } catch (_: Exception) {
            val out = try {
                java.nio.channels.FileChannel.open(candidate, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE, nofollow)
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                continue
            }
            val key = DownloadMover.identityOf(candidate)
            try {
                out.use { channel ->
                    java.nio.channels.FileChannel.open(part, java.nio.file.StandardOpenOption.READ, nofollow).use { input -> copy(input, channel) }
                    channel.force(true)
                }
            } catch (error: IOException) {
                removeIfStill(candidate, key)
                throw error
            }
            key ?: run {
                removeIfStill(candidate, key)
                throw IOException("The finished file cannot be read")
            }
        }
        if (!flushFolder(candidate.parent)) {
            removeIfStill(candidate, createdKey)
            throw DownloadNotDurable("The folder of the download could not be flushed")
        }
        if (!beforeRemovingPartial(candidate)) {
            // Both names keep their bytes when the record could not be made durable.
            throw DownloadNotDurable("The finished file address could not be saved")
        }
        // A saved final address does not grant ownership of anything put at the partial name since.
        trashPublishedFile(part, partKey, retirePartial)
        flushFolder(candidate.parent)
        return candidate
    }
    throw IOException("No free name for $name")
}

/** Removes [path] only while it is still the file with [key], which this download created. */
private fun removeIfStill(path: java.nio.file.Path, key: String?) {
    if (key == null) return
    runCatching { if (!Files.isSymbolicLink(path) && DownloadMover.sameIdentity(DownloadMover.identityOf(path), key)) Files.delete(path) }
}

/**
 * The partial file of a download, opened for writing without following a link: appended to when the
 * download resumes it, created with create-new when it starts a new partial,
 * so a link or another file put at that name is never written through or cut short.
 */
internal fun openPartial(path: java.nio.file.Path, append: Boolean): java.io.OutputStream {
    val options: Array<java.nio.file.OpenOption> = if (append) {
        arrayOf(java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.APPEND, java.nio.file.LinkOption.NOFOLLOW_LINKS)
    } else {
        arrayOf(java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.LinkOption.NOFOLLOW_LINKS)
    }
    return java.nio.channels.Channels.newOutputStream(java.nio.channels.FileChannel.open(path, *options))
}

/** A partial file at a name that is not this download's own: it is left alone and another name is taken. */
internal class PartialNotOurs : IOException("The partial file at that name is not this download's")

/**
 * Which partial file is a transfer's own: the one whose identity was recorded when this download created it.
 * Nothing that cannot be proven this way is resumed or replaced.
 */
internal class OwnedPartial(
    @Volatile var key: String?,
    private val onCreated: (String) -> Unit = {},
    private val trustExisting: Boolean = false,
) {
    fun proven(path: java.nio.file.Path): Boolean =
        trustExisting || (key != null && !Files.isSymbolicLink(path) && DownloadMover.sameIdentity(DownloadMover.identityOf(path), key))

    /** Records the identity of the partial file just created with create-new, and keeps it with the download. */
    fun created(path: java.nio.file.Path) {
        val identity = DownloadMover.identityOf(path) ?: return
        key = identity
        onCreated(identity)
    }

    companion object {
        /** For a caller that made the partial file itself (tests of the transfer). */
        fun trustingCaller() = OwnedPartial(null, trustExisting = true)
    }
}

/** The first of `name`, `name (2)`, `name (3)`, ... for which neither the file nor its partial file exists in [folder]. */
internal fun freeDownloadName(folder: java.nio.file.Path, name: String): String {
    val base = name.substringBeforeLast('.', name)
    val extension = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
    for (n in 2..999) {
        val candidate = "$base ($n)$extension"
        val taken = listOf(candidate, "$candidate.part").any { Files.exists(folder.resolve(it), java.nio.file.LinkOption.NOFOLLOW_LINKS) }
        if (!taken) return candidate
    }
    throw IOException("No free name for $name")
}

/** The rejected file goes to the Trash only while its recorded identity still matches. */
internal fun trashPublishedFile(path: java.nio.file.Path, key: String, moveToTrash: (java.nio.file.Path) -> Boolean): Boolean =
    runCatching {
        if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return@runCatching true
        if (Files.isSymbolicLink(path) || !DownloadMover.sameIdentity(DownloadMover.identityOf(path), key)) return@runCatching false
        moveToTrash(path) && !Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
    }.getOrDefault(false)

/** A web page arrived where a video was asked for. Its body is not written. */
internal class PageInsteadOfFile : IOException("The network sent a web page instead of the video")

/** Whether a response of [contentType] is a web page rather than a file. */
internal fun isWebPage(contentType: String?): Boolean {
    val type = contentType?.substringBefore(';')?.trim()?.lowercase() ?: return false
    return type == "text/html" || type == "application/xhtml+xml"
}

/**
 * How [error] failed, in the ways a network that blocks downloads makes transfers fail; null for others. A
 * refusal or a server error (403, 410, 5xx) is the source's, an expired or removed link: never counted.
 */
internal fun transferFailureKind(error: Throwable): TransferFailureKind? {
    val message = error.message.orEmpty()
    return when {
        error is PageInsteadOfFile -> TransferFailureKind.PageInsteadOfFile
        error is javax.net.ssl.SSLException -> TransferFailureKind.SecureConnection
        error is IOException && (message.contains("reset", ignoreCase = true) || message.contains("closed", ignoreCase = true)) -> TransferFailureKind.Reset
        else -> null
    }
}

private fun reportTransferFailure(url: String, kind: TransferFailureKind) {
    val host = runCatching { URI(url).host }.getOrNull() ?: return
    DesktopPoliteDownloads.onTransferFailure(host, kind)
}

/** The host and port a transfer talks to, for the round trip probe. */
internal fun endpointOf(url: String): TransferEndpoint {
    val uri = runCatching { URI(url) }.getOrNull()
    val port = uri?.port?.takeIf { it > 0 } ?: if (uri?.scheme.equals("http", ignoreCase = true)) 80 else 443
    return TransferEndpoint(uri?.host.orEmpty(), port)
}

/** How many first bytes of a body are looked at for a web page, at most... */
internal const val SniffBytes = 512

/** ...and waited for, at least (or the end of a shorter body): enough to see past a byte order mark and white space. */
internal const val SniffMinBytes = 64

/**
 * The first bytes of [body], which stay to be read. Gives up, by [cancelCall], when nothing comes in time
 * or the transfer is cancelled. [body] is not closed here: its read holds its own lock, so closing it from
 * this watcher would wait behind that read and the connection would stay open.
 */
internal suspend fun peekHead(body: java.io.PushbackInputStream, cancelCall: () -> Unit): ByteArray = coroutineScope {
    val sniffing = AtomicBoolean(true)
    val stalled = AtomicBoolean(false)
    val guard = launch {
        delay(DownloadsPlatformDownloader.stallTimeoutMs)
        if (sniffing.get()) {
            stalled.set(true)
            runCatching { cancelCall() }
        }
    }
    val cancelCloser = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (sniffing.get()) runCatching { cancelCall() }
        }
    }
    try {
        val bytes = runInterruptible(Dispatchers.IO) {
            val head = ByteArray(SniffBytes)
            var filled = 0
            while (filled < SniffMinBytes) {
                val read = body.read(head, filled, SniffBytes - filled)
                if (read <= 0) break
                filled += read
            }
            if (filled > 0) body.unread(head, 0, filled)
            head.copyOf(filled)
        }.also { sniffing.set(false) }
        if (stalled.get()) throw IOException("Connection stalled")
        bytes
    } catch (error: IOException) {
        currentCoroutineContext().ensureActive()
        throw if (stalled.get()) IOException("Connection stalled", error) else error
    } finally {
        guard.cancel()
        cancelCloser.cancel()
    }
}

/**
 * Whether a body starts like a web page: after a byte order mark and white space, "<!doctype html", "<html",
 * "<head", "<body" or "<?xml". No video container starts with "<".
 */
internal fun startsLikeWebPage(head: ByteArray): Boolean {
    var start = 0
    if (head.size >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) start = 3
    while (start < head.size && head[start].toInt().toChar().isWhitespace()) start++
    val text = head.copyOfRange(start, minOf(head.size, start + 16)).decodeToString().lowercase()
    return listOf("<!doctype html", "<html", "<head", "<body", "<?xml").any { text.startsWith(it) }
}

internal actual fun isTrustedHomeDownloadHost(host: String): Boolean = com.nuvio.app.core.network.TrustedHomeServers.contains(host)
