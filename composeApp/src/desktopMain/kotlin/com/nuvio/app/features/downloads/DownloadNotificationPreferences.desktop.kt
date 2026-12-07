package com.nuvio.app.features.downloads

import com.nuvio.app.core.storage.DesktopStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One process-owned writer. Navigation cannot cancel an accepted preference change. */
internal class DownloadNotificationPreferenceWriter(
    scope: CoroutineScope,
    private val read: () -> Boolean,
    private val write: (Boolean) -> Unit,
) {
    private data class Change(val value: Boolean?, val load: Boolean, val done: CompletableDeferred<Unit>)
    private val changes = Channel<Change>(Channel.UNLIMITED)
    private val _enabled = MutableStateFlow(true)
    private val _ready = MutableStateFlow(false)
    val enabled = _enabled.asStateFlow()
    val ready = _ready.asStateFlow()

    init {
        scope.launch {
            for (change in changes) {
                try {
                    if (change.value == null && change.load) {
                        _enabled.value = read()
                        _ready.value = true
                    } else if (change.value != null) {
                        write(change.value)
                        _enabled.value = change.value
                    }
                    change.done.complete(Unit)
                } catch (error: Exception) {
                    change.done.completeExceptionally(error)
                }
            }
        }
    }

    fun load(): CompletableDeferred<Unit> = submit(null)
    fun setEnabled(value: Boolean): CompletableDeferred<Unit> = submit(value)
    fun flush(): CompletableDeferred<Unit> = submit(null, load = false)
    private fun submit(value: Boolean?, load: Boolean = true): CompletableDeferred<Unit> {
        val done = CompletableDeferred<Unit>()
        if (changes.trySend(Change(value, load, done)).isFailure) done.completeExceptionally(IllegalStateException("Preference writer stopped"))
        return done
    }
}

internal object DownloadNotificationPreferences {
    private val store get() = DesktopStorage.store("download_notifications")
    private val writer = DownloadNotificationPreferenceWriter(
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        read = { store.getString("enabled")?.toBooleanStrictOrNull() ?: true },
        write = { store.putString("enabled", it.toString()) },
    )
    val enabled = writer.enabled
    val ready = writer.ready
    val authorization = MutableStateFlow(-1)
    suspend fun load() = writer.load().await()
    fun setEnabled(value: Boolean) = writer.setEnabled(value)
    suspend fun flush() = writer.flush().await()
}
