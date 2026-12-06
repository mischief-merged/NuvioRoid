package com.nuvio.app.features.downloads

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.takeWhile
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

internal actual object DownloadsPlatformDownloader {
    private var appContext: Context? = null
    private var downloadScheduler: AndroidDownloadScheduler? = null
    private val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeLimits = ConcurrentHashMap<String, DownloadTransferLimits>()
    private val announcedSizeReporters = ConcurrentHashMap<String, (Long, Long?) -> Unit>()

    fun initialize(context: Context) {
        scheduler(context)
    }

    @Synchronized
    internal fun scheduler(context: Context): AndroidDownloadScheduler {
        appContext = context.applicationContext
        return downloadScheduler ?: AndroidDownloadScheduler(context.applicationContext).also { created ->
            downloadScheduler = created
            ioScope.launch { reportAndroidDownloadsFreeSpace(created.directory) }
        }
    }

    internal fun limitsFor(downloadId: String): DownloadTransferLimits? = activeLimits[downloadId]

    /** Tells the repository the size the server announced, on the download thread, before a storage hold. */
    internal fun reportAnnouncedSize(downloadId: String, downloadedBytes: Long, totalBytes: Long?) {
        announcedSizeReporters[downloadId]?.invoke(downloadedBytes, totalBytes)
    }

    private fun clearAnnouncedSizeReporter(downloadId: String, reporter: (Long, Long?) -> Unit) {
        if (announcedSizeReporters[downloadId] === reporter) announcedSizeReporters.remove(downloadId)
    }

    internal fun clearLimits(downloadId: String, limits: DownloadTransferLimits?) {
        if (limits != null) {
            activeLimits.remove(downloadId, limits)
        } else {
            activeLimits.remove(downloadId)
        }
    }

    internal fun managedTransfers(): List<AndroidDownloadTransfer> =
        downloadScheduler?.store?.transfers?.value?.values?.toList().orEmpty()

    actual fun restoreItem(item: DownloadItem): DownloadItem = downloadScheduler?.restore(item)
        ?: if (item.status == DownloadStatus.Downloading) item.copy(status = DownloadStatus.Paused) else item

    actual fun start(
        request: DownloadPlatformRequest,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
        onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
        onFailure: (message: String) -> Unit,
        onPaused: () -> Unit,
    ): DownloadsTaskHandle {
        val scheduler = checkNotNull(downloadScheduler) { "Downloads are not initialized" }
        val limits = request.limits
        if (limits != null) {
            activeLimits[request.item.id] = limits
        } else {
            activeLimits.remove(request.item.id)
        }
        val transfer = scheduler.enqueue(request.item)
        announcedSizeReporters[request.item.id] = onProgress
        val observer = observerScope.launch {
            try {
                scheduler.store.transfers.map { it[request.destinationFileName] }
                    .distinctUntilChanged()
                    .takeWhile { current ->
                        if (current == null || current.generation != transfer.generation) return@takeWhile false
                        val item = current.item
                        when (item.status) {
                            DownloadStatus.Downloading -> onProgress(item.downloadedBytes, item.totalBytes)
                            DownloadStatus.Completed -> onSuccess(checkNotNull(item.localFileUri), item.totalBytes)
                            DownloadStatus.Failed -> onFailure(item.errorMessage ?: "Download failed")
                            DownloadStatus.Paused -> onPaused()
                        }
                        item.status == DownloadStatus.Downloading
                    }.collect()
            } finally {
                clearAnnouncedSizeReporter(request.item.id, onProgress)
                clearLimits(request.item.id, limits)
            }
        }
        return object : DownloadsTaskHandle {
            override fun cancel() {
                clearAnnouncedSizeReporter(request.item.id, onProgress)
                clearLimits(request.item.id, limits)
                observer.cancel()
                if (scheduler.store.get(request.destinationFileName)?.generation == transfer.generation) {
                    scheduler.pause(request.destinationFileName)
                }
            }
        }
    }

    actual fun removeFile(localFileUri: String?): Boolean {
        if (localFileUri.isNullOrBlank()) return false
        val file = localFileUri.toLocalFileOrNull() ?: return false
        return runCatching { file.delete() }.getOrDefault(false)
    }

    actual fun removePartialFile(destinationFileName: String): Boolean {
        val scheduler = downloadScheduler ?: return false
        scheduler.remove(destinationFileName)
        return true
    }

    actual fun retirePartial(item: DownloadItem): Boolean = removePartialFile(item.fileName)

    actual fun retireSupersededPartials(item: DownloadItem): Set<String> = emptySet()

    actual fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String): String? {
        localFileUri
            ?.toLocalFileOrNull()
            ?.takeIf { it.exists() }
            ?.let { return it.toURI().toString() }

        val context = appContext ?: return null
        val fileName = destinationFileName.trim().takeIf { it.isNotBlank() }
            ?: localFileUri
                ?.toLocalFileOrNull()
                ?.name
                ?.takeIf { it.isNotBlank() }
            ?: return null
        val downloadsDir = File(context.filesDir, "downloads")
        val localFile = File(downloadsDir, fileName)
        return localFile.takeIf { it.exists() }?.toURI()?.toString()
    }

    actual fun openDownloadsDirectory(): Boolean {
        val context = appContext ?: return false
        val downloadsDir = File(context.filesDir, "downloads").apply { mkdirs() }
        val uri = runCatching {
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                downloadsDir,
            )
        }.getOrNull() ?: return false

        val intents = listOf(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "resource/folder")
            },
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "vnd.android.document/directory")
            },
            Intent(Intent.ACTION_VIEW).apply {
                data = uri
            },
        )

        return intents.any { intent ->
            intent.addCategory(Intent.CATEGORY_DEFAULT)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)

            runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        }
    }
}

private fun String.toLocalFileOrNull(): File? {
    return runCatching {
        if (startsWith("file:")) {
            File(URI(this))
        } else {
            File(this)
        }
    }.getOrNull()
}

internal actual fun isTrustedHomeDownloadHost(host: String): Boolean = false
