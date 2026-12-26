package com.nuvio.app.features.auth

import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.network.ServerConfiguration
import com.nuvio.app.core.network.ServerConfigurationRepository
import com.nuvio.app.core.network.ServerDiscoveryException
import com.nuvio.app.core.network.ServerDiscoveryFailure
import com.nuvio.app.core.network.ServerDiscoveryService
import com.nuvio.app.isDesktop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class ServerSwitchFailure {
    SessionClear,
    Save,
    Restart,
}

internal sealed interface ServerSwitchResult {
    data object Completed : ServerSwitchResult
    data object Cancelled : ServerSwitchResult
    data class Failed(val reason: ServerSwitchFailure) : ServerSwitchResult
}

internal class ServerSwitchStageException(
    val failure: ServerSwitchFailure,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

data class ServerConnectionUiState(
    val activeServer: ServerConfiguration = ServerConfigurationRepository.active.value,
    val isDiscovering: Boolean = false,
    val isSwitching: Boolean = false,
    val discoveredServer: ServerConfiguration? = null,
    val failure: ServerDiscoveryFailure? = null,
    val statusCode: Int? = null,
    val switchFailure: ServerSwitchFailure? = null,
)

object ServerConnectionController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(ServerConnectionUiState())
    val state: StateFlow<ServerConnectionUiState> = _state.asStateFlow()
    private var discoveryJob: Job? = null
    private var switchJob: Job? = null

    fun discover(url: String) {
        if (_state.value.isDiscovering || _state.value.isSwitching) return
        discoveryJob?.cancel()
        discoveryJob = scope.launch {
            _state.update {
                it.copy(
                    isDiscovering = true,
                    discoveredServer = null,
                    failure = null,
                    statusCode = null,
                    switchFailure = null,
                )
            }
            ServerDiscoveryService.discover(url).fold(
                onSuccess = { server ->
                    _state.update { it.copy(isDiscovering = false, discoveredServer = server) }
                },
                onFailure = { error ->
                    val discoveryError = error as? ServerDiscoveryException
                    _state.update {
                        it.copy(
                            isDiscovering = false,
                            failure = discoveryError?.failure ?: ServerDiscoveryFailure.ConnectionFailed,
                            statusCode = discoveryError?.statusCode,
                        )
                    }
                },
            )
        }
    }

    fun connectDiscovered() {
        val server = _state.value.discoveredServer ?: return
        switchServer(
            desktopSave = { ServerConfigurationRepository.stageCustom(server) },
            mobileSave = { ServerConfigurationRepository.saveCustom(server) },
        )
    }

    fun useOfficial() {
        if (!_state.value.activeServer.isCustom) return
        switchServer(
            desktopSave = ServerConfigurationRepository::stageOfficial,
            mobileSave = ServerConfigurationRepository::useOfficial,
        )
    }

    fun resetDiscovery() {
        if (_state.value.isSwitching) return
        discoveryJob?.cancel()
        discoveryJob = null
        _state.update {
            it.copy(
                activeServer = ServerConfigurationRepository.active.value,
                isDiscovering = false,
                discoveredServer = null,
                failure = null,
                statusCode = null,
                switchFailure = null,
            )
        }
    }

    private fun switchServer(
        desktopSave: () -> Boolean,
        mobileSave: () -> Boolean,
    ) {
        if (_state.value.isSwitching) return
        switchJob = scope.launch {
            _state.update { it.copy(isSwitching = true, failure = null, switchFailure = null) }
            try {
                when (
                    val outcome = AuthRepository.switchServerSerialized(
                        stageOnlyForRestart = isDesktop,
                        saveConfiguration = if (isDesktop) desktopSave else mobileSave,
                    )
                ) {
                    ServerSwitchResult.Completed -> {
                        _state.value = ServerConnectionUiState(
                            activeServer = ServerConfigurationRepository.active.value,
                        )
                    }
                    ServerSwitchResult.Cancelled -> {
                        _state.update {
                            it.copy(
                                activeServer = ServerConfigurationRepository.active.value,
                                isSwitching = false,
                                switchFailure = null,
                            )
                        }
                    }
                    is ServerSwitchResult.Failed -> {
                        _state.update { it.copy(isSwitching = false, switchFailure = outcome.reason) }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                _state.update { it.copy(isSwitching = false, switchFailure = ServerSwitchFailure.Restart) }
            }
        }
    }

    internal suspend fun resetForTest() {
        discoveryJob?.cancel()
        discoveryJob = null
        val switching = switchJob
        switchJob = null
        switching?.cancel()
        switching?.join()
        _state.value = ServerConnectionUiState(
            activeServer = ServerConfigurationRepository.active.value,
        )
    }
}
