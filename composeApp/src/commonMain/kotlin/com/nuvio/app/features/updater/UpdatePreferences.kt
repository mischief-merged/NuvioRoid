package com.nuvio.app.features.updater

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class UpdatePreferences(
    versionName: String = AppUpdaterPlatform.currentVersionName,
    private val readChannel: () -> String? = AppUpdaterPlatform::getUpdateChannel,
    private val writeChannel: (String) -> Unit = AppUpdaterPlatform::setUpdateChannel,
    private val writeIgnoredTag: (String?) -> Unit = AppUpdaterPlatform::setIgnoredTag,
    private val readAutoDailyCheck: () -> Boolean = AppUpdaterPlatform::getAutoDailyCheckEnabled,
    private val writeAutoDailyCheck: (Boolean) -> Unit = AppUpdaterPlatform::setAutoDailyCheckEnabled,
    private val readLastCheckEpochMs: () -> Long? = AppUpdaterPlatform::getLastCheckEpochMs,
    private val writeLastCheckEpochMs: (Long) -> Unit = AppUpdaterPlatform::setLastCheckEpochMs,
    private val readLastWhatsNewVersion: () -> String? = AppUpdaterPlatform::getLastWhatsNewVersion,
    private val writeLastWhatsNewVersion: (String?) -> Unit = AppUpdaterPlatform::setLastWhatsNewVersion,
    private val persistDefaults: Boolean = AppUpdaterPlatform.isSupported,
    private val backgroundStorage: Boolean = persistDefaults && AppUpdaterPlatform.usesForkUpdateFeed,
    private val singleChannel: Boolean = AppUpdaterPlatform.hasSingleUpdateChannel,
) {
    private val storedChannel = if (backgroundStorage) null else UpdateChannel.fromStoredValue(readChannel())
    private val defaultChannel = if (singleChannel) {
        UpdateChannel.ALL_RELEASES
    } else {
        storedChannel ?: UpdateChannel.defaultForVersion(versionName)
    }
    private val _channel = MutableStateFlow(defaultChannel)
    val channel = _channel.asStateFlow()

    private val _autoDailyCheckEnabled = MutableStateFlow(if (backgroundStorage) true else readAutoDailyCheck())
    val autoDailyCheckEnabled = _autoDailyCheckEnabled.asStateFlow()

    private val _lastCheckEpochMs = MutableStateFlow<Long?>(if (backgroundStorage) null else readLastCheckEpochMs())
    val lastCheckEpochMs = _lastCheckEpochMs.asStateFlow()

    private val _lastWhatsNewVersion = MutableStateFlow<String?>(if (backgroundStorage) null else readLastWhatsNewVersion())
    val lastWhatsNewVersion = _lastWhatsNewVersion.asStateFlow()

    private val ready = CompletableDeferred<Unit>()
    val isReady: Boolean get() = ready.isCompleted
    private val storageHealthy = MutableStateFlow(true)
    private val pendingWrites = Channel<() -> Unit>(Channel.UNLIMITED)
    private val autoChanged = MutableStateFlow(false)
    private val seenChanged = MutableStateFlow(false)

    init {
        if (backgroundStorage) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                runCatching {
                    val stored = UpdateChannel.fromStoredValue(readChannel())
                    if (!singleChannel && stored != null) _channel.value = stored
                    val auto = readAutoDailyCheck()
                    if (!autoChanged.value) _autoDailyCheckEnabled.value = auto
                    _lastCheckEpochMs.value = readLastCheckEpochMs()
                    val seen = readLastWhatsNewVersion()
                    if (!seenChanged.value) _lastWhatsNewVersion.value = seen
                    if (persistDefaults && stored != _channel.value) writeChannel(_channel.value.storedValue)
                }.onFailure { storageHealthy.value = false }
                ready.complete(Unit)
                for (write in pendingWrites) runCatching { write() }.onFailure { storageHealthy.value = false }
            }
        } else {
            if (persistDefaults && (storedChannel == null || storedChannel != defaultChannel)) save { writeChannel(_channel.value.storedValue) }
            ready.complete(Unit)
        }
    }

    suspend fun awaitReady() { ready.await() }
    suspend fun awaitPersistence(): Boolean {
        awaitReady()
        if (backgroundStorage) {
            val drained = CompletableDeferred<Unit>()
            pendingWrites.send { drained.complete(Unit) }
            drained.await()
        }
        return storageHealthy.value
    }
    private fun save(write: () -> Unit) {
        if (backgroundStorage) pendingWrites.trySend(write) else runCatching(write).onFailure { storageHealthy.value = false }
    }

    fun setChannel(channel: UpdateChannel) {
        val selectedChannel = if (singleChannel) UpdateChannel.ALL_RELEASES else channel
        if (_channel.value == selectedChannel) return
        _channel.value = selectedChannel
        save { writeChannel(selectedChannel.storedValue); writeIgnoredTag(null) }
    }

    fun setAutoDailyCheckEnabled(enabled: Boolean) {
        if (_autoDailyCheckEnabled.value == enabled) return
        autoChanged.value = true
        _autoDailyCheckEnabled.value = enabled
        save { writeAutoDailyCheck(enabled) }
    }

    fun recordCheckCompleted(epochMs: Long) {
        _lastCheckEpochMs.value = epochMs
        save { writeLastCheckEpochMs(epochMs) }
    }

    fun shouldShowWhatsNew(currentVersion: String): Boolean =
        shouldShowWhatsNewForVersion(currentVersion, _lastWhatsNewVersion.value)

    fun markWhatsNewSeen(version: String) {
        val normalized = version.trim()
        if (normalized.isEmpty() || _lastWhatsNewVersion.value == normalized) return
        seenChanged.value = true
        _lastWhatsNewVersion.value = normalized
        save { writeLastWhatsNewVersion(normalized) }
    }

    companion object {
        val shared by lazy {
            if (AppUpdaterPlatform.usesForkUpdateFeed && !com.nuvio.app.core.build.AppFeaturePolicy.inAppUpdaterEnabled) {
                UpdatePreferences(
                    readChannel = { null }, writeChannel = {}, writeIgnoredTag = {},
                    readAutoDailyCheck = { true }, writeAutoDailyCheck = {},
                    readLastCheckEpochMs = { null }, writeLastCheckEpochMs = {},
                    readLastWhatsNewVersion = { null }, writeLastWhatsNewVersion = {}, persistDefaults = false,
                )
            } else UpdatePreferences()
        }

        internal fun shouldShowWhatsNewForVersion(
            currentVersion: String,
            lastSeenVersion: String?,
        ): Boolean {
            val normalizedCurrent = currentVersion.trim()
            if (normalizedCurrent.isEmpty()) return false
            return lastSeenVersion?.trim() != normalizedCurrent
        }
    }
}
