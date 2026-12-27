package com.ogh.app.viewmodel

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pedro.common.ConnectChecker
import com.ogh.app.ScreenCaptureService
import com.ogh.app.data.AppSettingsStore
import com.ogh.app.data.ProviderDestinationSettings
import com.ogh.shared.data.DestinationRepository
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationConnectionStatus
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.LogLevel
import com.ogh.shared.domain.PlannedEndpoint
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamEndpointPlanner
import com.ogh.shared.domain.StreamingStats
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.Subsystems
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.ogh.shared.validation.RtmpValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.logging.Level
import java.util.logging.Logger

/**
 * ViewModel managing streaming UI state and service coordination.
 *
 * Bridges the Compose UI layer with the [ScreenCaptureService].
 * Owns all mutable state and exposes it as observable [StateFlow]s.
 *
 * Supports multi-destination streaming via [DestinationRepository].
 */
class StreamViewModel(
    private val settingsStore: AppSettingsStore? = null,
    private val providerSettings: ProviderDestinationSettings? = null,
) : ViewModel(), ConnectChecker {

    // --- Destination Management ---
    val destinationRepository = DestinationRepository()
    private val providerPreferenceLock = Mutex()
    private val disconnectingProviders = mutableSetOf<StreamingProvider>()
    private var destinationsRestored = false
    private var statusBeforeSwitchSaveError: String? = null
    /**
     * Connections completed during a session, shown once the session no longer locks the list if
     * their account is still stored, as reported by the check kept with each one.
     */
    private val connectionsAfterSession = mutableMapOf<StreamingProvider, () -> Boolean>()
    /** Latest authorization of each provider; earlier ones are stale. Changed only on the main thread. */
    private val connectionGenerations = mutableMapOf<StreamingProvider, Long>()
    /**
     * Authorizations that replaced an account being disconnected and have not added their
     * destination yet, keyed by provider. Cleared once the destination is added or the user sets
     * the switch, so a late result never overrides a newer choice.
     */
    private val pendingReplacements = mutableMapOf<StreamingProvider, Long>()
    /** Latest authorization of each provider whose account was revoked; it and earlier ones are retired. */
    private val revokedConnections = mutableMapOf<StreamingProvider, Long>()
    /** Providers whose saved switch [prepareProviderSignIn] cleared while their account was being disconnected. */
    private val choicesClearedDuringDisconnect = mutableSetOf<StreamingProvider>()
    private var connectionsAfterSessionJob: Job? = null
    private val destinationNotices = Channel<String>(Channel.BUFFERED)
    val destinationMessages = destinationNotices.receiveAsFlow()

    private fun destinationError(message: String) {
        _statusMessage.value = message
        destinationNotices.trySend(message)
    }

    // --- Stream State ---
    private val _streamState = MutableStateFlow(StreamState.IDLE)
    val streamState: StateFlow<StreamState> = _streamState.asStateFlow()

    private val _statusMessage = MutableStateFlow(READY_MESSAGE)
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _streamingStats = MutableStateFlow(StreamingStats())
    val streamingStats: StateFlow<StreamingStats> = _streamingStats.asStateFlow()

    private val _isSourceSwitching = MutableStateFlow(false)
    val isSourceSwitching: StateFlow<Boolean> = _isSourceSwitching.asStateFlow()

    /** RTMP state of each destination in the current session, keyed by destination ID. */
    private val _destinationStatuses = MutableStateFlow<Map<String, DestinationConnectionStatus>>(emptyMap())
    val destinationStatuses: StateFlow<Map<String, DestinationConnectionStatus>> =
        _destinationStatuses.asStateFlow()

    // --- Settings ---
    private val _videoSettings = MutableStateFlow(VideoSettings())
    val videoSettings: StateFlow<VideoSettings> = _videoSettings.asStateFlow()

    private val _audioSettings = MutableStateFlow(AudioSettings())
    val audioSettings: StateFlow<AudioSettings> = _audioSettings.asStateFlow()

    private val _streamMetadata = MutableStateFlow(StreamMetadata())
    val streamMetadata: StateFlow<StreamMetadata> = _streamMetadata.asStateFlow()

    private val _settingsLoaded = MutableStateFlow(false)
    val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

    private var streamStartTimeMs: Long = 0
    private var providerEndpoints: Map<DestinationType, String> = emptyMap()
    private var settingsSnapshot = AppSettings()
    private val settingsSaveRequests = Channel<AppSettings>(Channel.CONFLATED)
    private var stopRequested = false

    init {
        if (settingsStore == null) {
            _settingsLoaded.value = true
        } else {
            viewModelScope.launch {
                applySettingsSnapshot(settingsStore.load())
                _settingsLoaded.value = true
                for (snapshot in settingsSaveRequests) {
                    settingsStore.save(snapshot)
                }
            }
        }
    }

    // --- Destination CRUD ---

    /** Adds a new destination after validation. Returns error message or null on success. */
    fun addDestination(
        name: String,
        url: String,
        key: String,
        colorHex: String = Destination.DEFAULT_COLOR_HEX,
    ): String? {
        if (_streamState.value.locksConfiguration) return CONFIGURATION_LOCKED_MESSAGE
        val error = RtmpValidator.validateDestination(url, key, name)
        if (error != null) return error

        val dest = Destination(
            id = generateId(),
            name = name.trim(),
            rtmpUrl = url.trim(),
            streamKey = key.trim(),
            colorHex = colorHex,
        )
        destinationRepository.addDestination(dest)
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination added: ${dest.name}")
        return null
    }

    /** Updates an existing destination. Returns error message or null on success. */
    fun updateDestination(id: String, name: String, url: String, key: String, colorHex: String): String? {
        if (_streamState.value.locksConfiguration) return CONFIGURATION_LOCKED_MESSAGE
        val error = RtmpValidator.validateDestination(url, key, name)
        if (error != null) return error

        val existing = destinationRepository.getById(id) ?: return "Destination not found"
        destinationRepository.updateDestination(
            existing.copy(
                name = name.trim(),
                rtmpUrl = url.trim(),
                streamKey = key.trim(),
                colorHex = colorHex,
            )
        )
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination updated: ${name.trim()}")
        return null
    }

    /** Removes a destination by ID. */
    fun removeDestination(id: String) {
        if (_streamState.value.locksConfiguration) return
        val dest = destinationRepository.getById(id)
        destinationRepository.removeDestination(id)
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination removed: ${dest?.name ?: id}")
    }

    /** Toggles a destination, saving provider choices before enabling broadcast to it. */
    fun toggleDestination(id: String) {
        if (_streamState.value.locksConfiguration) return
        val destination = destinationRepository.getById(id) ?: return
        val provider = providerOf(destination.type)
        val store = providerSettings
        if (provider == null || store == null) {
            destinationRepository.toggleEnabled(id)
            return
        }

        viewModelScope.launch {
            providerPreferenceLock.withLock {
                if (_streamState.value.locksConfiguration) return@withLock
                // The account is being revoked; its destination is about to be removed.
                if (provider in disconnectingProviders) return@withLock
                val current = destinationRepository.getById(id) ?: return@withLock
                val enabled = !current.enabled
                val saveError = switchSaveError(provider)
                try {
                    store.setEnabled(provider, enabled)
                    // Only a saved choice supersedes a connection still waiting for its destination.
                    connectionsAfterSession -= provider
                    pendingReplacements -= provider
                    destinationRepository.updateDestination(current.copy(enabled = enabled))
                    // A saved switch supersedes its own save error and the restore-time read error.
                    if (_statusMessage.value == saveError || _statusMessage.value == PROVIDER_LOAD_ERROR) {
                        _statusMessage.value = statusBeforeSwitchSaveError ?: READY_MESSAGE
                        statusBeforeSwitchSaveError = null
                    }
                } catch (_: IOException) {
                    when (_statusMessage.value) {
                        in switchSaveErrors -> Unit
                        PROVIDER_LOAD_ERROR -> statusBeforeSwitchSaveError = null
                        else -> statusBeforeSwitchSaveError = _statusMessage.value
                    }
                    destinationError(saveError)
                }
            }
        }
    }

    /** Restores connected accounts without defaulting to on if preferences cannot be read. */
    suspend fun restoreDestinations(
        manual: List<Destination>,
        accountsLoadedSuccessfully: Boolean = true,
        connectedProviders: () -> Set<StreamingProvider>,
    ) = providerPreferenceLock.withLock {
        // Activity recreation during a session keeps the list the session started with.
        if (destinationsRestored && _streamState.value.locksConfiguration) return@withLock
        val states = loadProviderDestinationStates()
        val connected = connectedProviders()
        destinationRepository.restoreDestinations(
            manual,
            connected.associateWith { states?.getOrDefault(it, true) == true },
        )
        destinationsRestored = true
        // Retry interrupted cleanup only when the account list is authoritative.
        if (accountsLoadedSuccessfully && states != null) {
            for (provider in states.keys - connected) clearDisconnectedChoice(provider)
        }
    }

    /**
     * Clears the saved switch of [provider] just before a new sign-in stores its account, when no
     * account is stored or the stored one is being disconnected. That switch belongs to an earlier
     * account, so if the app stops before the new connection saves its own switch, the next launch
     * starts the new account on instead of applying the earlier account's choice. A stored account
     * that is not being disconnected keeps its switch.
     */
    suspend fun prepareProviderSignIn(
        provider: StreamingProvider,
        hasAccount: () -> Boolean,
    ) = providerPreferenceLock.withLock {
        val disconnecting = provider in disconnectingProviders
        if (hasAccount() && !disconnecting) return@withLock
        try {
            providerSettings?.clearEnabled(provider)
            if (disconnecting) choicesClearedDuringDisconnect += provider
        } catch (_: IOException) {
            // The connection saves its own switch once it completes; startup retries the cleanup
            // if no account remains.
            log(Subsystems.STREAMER, LogLevel.WARNING, "Could not clear the earlier ${provider.displayName} switch")
        }
    }

    /**
     * Records an authorization of [provider] at the moment its account is stored, before any
     * follow-up lookup. An authorization stored while an earlier account is being disconnected
     * replaces that account, so it starts on even if its lookup finishes after the disconnection.
     * Call on the main thread, without suspending between storing the account and this call.
     */
    fun beginProviderConnection(provider: StreamingProvider): ProviderConnection {
        val generation = (connectionGenerations[provider] ?: 0L) + 1
        connectionGenerations[provider] = generation
        if (provider in disconnectingProviders || provider in pendingReplacements) {
            pendingReplacements[provider] = generation
        }
        return ProviderConnection(provider, generation)
    }

    /** False once a newer authorization of the same provider has begun. */
    fun isCurrentConnection(connection: ProviderConnection): Boolean =
        connectionGenerations[connection.provider] == connection.generation

    /**
     * Adds the destination of a newly connected provider account, switched on like any fresh
     * connection. A choice left by an earlier account of the provider is overwritten rather than
     * inherited, including for an account that replaces one being disconnected, as recorded by
     * [beginProviderConnection] for [connection], unless the user has set the switch since.
     *
     * When the provider is already connected and not being replaced, its switch is left as the
     * user set it: a second authorization that completes later must not undo a newer choice. A
     * [connection] superseded by a newer authorization changes nothing; the newer one completes
     * the connection. During a session the choice is saved, the session keeps its destination
     * list, and the new connection is shown once the session ends. Returns false when
     * [isCurrentAccount] reports that the account was removed while this call waited, so the
     * caller does not report a connection that no longer exists.
     */
    suspend fun addProviderDestination(
        provider: StreamingProvider,
        connection: ProviderConnection? = null,
        isCurrentAccount: () -> Boolean = { true },
    ): Boolean = providerPreferenceLock.withLock {
        if (!isCurrentAccount()) return@withLock false
        // An authorization whose account was revoked while its lookup ran is not connected.
        if (connection != null && connection.generation <= (revokedConnections[provider] ?: 0L)) {
            return@withLock false
        }
        if (connection != null && !isCurrentConnection(connection)) return@withLock true
        val replacesAccount = connection != null && pendingReplacements[provider] == connection.generation
        if (connection != null) pendingReplacements -= provider
        val connected = destinationRepository.destinations.value.any { providerOf(it.type) == provider } ||
            provider in connectionsAfterSession
        if (connected && provider !in disconnectingProviders && !replacesAccount) return@withLock true
        try {
            providerSettings?.setEnabled(provider, true)
        } catch (_: IOException) {
            destinationError(
                "Connected to ${provider.displayName}, but could not save its switch. " +
                    "It may be off after the app restarts.",
            )
        }
        // The save suspends without guarding the account store, so the account may have been
        // removed or replaced meanwhile.
        if (!isCurrentAccount()) return@withLock false
        if (connection != null && !isCurrentConnection(connection)) return@withLock true
        if (_streamState.value.locksConfiguration) {
            showWhenSessionEnds(provider, isCurrentAccount)
        } else {
            showConnectedProvider(provider)
        }
        true
    }

    private fun showConnectedProvider(provider: StreamingProvider) {
        destinationRepository.addProviderDestination(provider, enabled = true)
        destinationRepository.destinations.value.firstOrNull { providerOf(it.type) == provider }?.let { existing ->
            if (!existing.enabled) destinationRepository.updateDestination(existing.copy(enabled = true))
        }
    }

    /** Called with the preference lock held. */
    private fun showWhenSessionEnds(provider: StreamingProvider, isCurrentAccount: () -> Boolean) {
        connectionsAfterSession[provider] = isCurrentAccount
        if (connectionsAfterSessionJob != null) return
        connectionsAfterSessionJob = viewModelScope.launch {
            do {
                _streamState.first { !it.locksConfiguration }
                val shown = providerPreferenceLock.withLock {
                    if (_streamState.value.locksConfiguration) return@withLock false
                    // An account removed during the session must not get a destination afterwards.
                    for ((provider, isCurrentAccount) in connectionsAfterSession) {
                        if (isCurrentAccount()) showConnectedProvider(provider)
                    }
                    connectionsAfterSession.clear()
                    connectionsAfterSessionJob = null
                    true
                }
            } while (!shown)
        }
    }

    /**
     * Revokes a provider account, then removes its destination and saved choice.
     *
     * The preference lock is not held during [revoke], so a slow revocation never blocks Go Live
     * for other destinations or switch changes for other providers. The saved choice is kept until
     * revocation succeeds, including on cancellation or process death. [ownsAccount] is checked
     * after revocation: when a new connection has replaced the account meanwhile, the replacement
     * keeps its credentials and destination.
     */
    suspend fun removeProviderDestination(
        provider: StreamingProvider,
        revoke: suspend () -> Boolean = { true },
        ownsAccount: () -> Boolean = { true },
        forgetAccount: () -> Unit = {},
    ): Boolean {
        val started = providerPreferenceLock.withLock {
            when {
                _streamState.value.locksConfiguration -> {
                    destinationNotices.trySend(CONFIGURATION_LOCKED_MESSAGE)
                    false
                }
                provider in disconnectingProviders -> false
                else -> {
                    disconnectingProviders += provider
                    true
                }
            }
        }
        if (!started) return false
        try {
            if (!revoke()) {
                providerPreferenceLock.withLock {
                    restoreChoiceClearedDuringDisconnect(provider, ownsAccount)
                }
                return false
            }
            return providerPreferenceLock.withLock {
                // Nothing may suspend between the ownership check and the deletion below.
                if (!ownsAccount()) {
                    destinationNotices.trySend(
                        "${provider.displayName} was connected again during disconnection. The new connection was kept.",
                    )
                    return@withLock false
                }
                forgetAccount()
                connectionsAfterSession -= provider
                pendingReplacements -= provider
                revokedConnections[provider] = connectionGenerations[provider] ?: 0L
                destinationRepository.removeProviderDestination(provider)
                if (clearDisconnectedChoice(provider)) {
                    destinationNotices.trySend("Disconnected from ${provider.displayName}")
                }
                true
            }
        } finally {
            disconnectingProviders -= provider
            choicesClearedDuringDisconnect -= provider
        }
    }

    /**
     * Called with the preference lock held after a failed revocation. When a sign-in cleared the
     * switch of the account that stays connected, saves the switch it still shows again.
     */
    private suspend fun restoreChoiceClearedDuringDisconnect(
        provider: StreamingProvider,
        ownsAccount: () -> Boolean,
    ) {
        if (provider !in choicesClearedDuringDisconnect || !ownsAccount()) return
        val row = destinationRepository.destinations.value.firstOrNull { providerOf(it.type) == provider } ?: return
        try {
            providerSettings?.setEnabled(provider, row.enabled)
        } catch (_: IOException) {
            destinationError(switchSaveError(provider))
        }
    }

    private suspend fun clearDisconnectedChoice(provider: StreamingProvider): Boolean =
        try {
            providerSettings?.clearEnabled(provider)
            true
        } catch (_: IOException) {
            destinationError("Disconnected from ${provider.displayName} but could not clear its switch. Will retry on startup.")
            false
        }

    private suspend fun loadProviderDestinationStates(): Map<StreamingProvider, Boolean>? =
        try {
            providerSettings?.loadEnabled() ?: emptyMap()
        } catch (_: IOException) {
            destinationError(PROVIDER_LOAD_ERROR)
            null
        }

    private fun providerOf(type: DestinationType): StreamingProvider? = when (type) {
        DestinationType.RTMP_MANUAL -> null
        DestinationType.YOUTUBE_OAUTH -> StreamingProvider.YOUTUBE
        DestinationType.TWITCH_OAUTH -> StreamingProvider.TWITCH
    }

    private fun switchSaveError(provider: StreamingProvider) =
        "Could not save the ${provider.displayName} destination setting."

    private val switchSaveErrors = StreamingProvider.entries.map(::switchSaveError).toSet()

    // --- Settings Updates ---

    fun updateVideoSettings(settings: VideoSettings) {
        if (_streamState.value.locksConfiguration) return
        _videoSettings.value = settings
        persistSettings()
    }

    fun updateAudioSettings(settings: AudioSettings) {
        if (_streamState.value.locksConfiguration) return
        _audioSettings.value = settings
        persistSettings()
    }

    fun toggleMicrophone() {
        val current = _audioSettings.value
        updateAudioSettings(
            current.copy(
                enableMicrophone = !current.enableMicrophone,
            ),
        )
    }

    fun toggleSystemAudio() {
        val current = _audioSettings.value
        updateAudioSettings(
            current.copy(
                enableSystemAudio = !current.enableSystemAudio,
            ),
        )
    }

    fun commitLiveAudioSettings(settings: AudioSettings) {
        if (_streamState.value !in setOf(
                StreamState.STREAMING,
                StreamState.PAUSED,
            )
        ) {
            return
        }

        _audioSettings.value = settings
        persistSettings()
    }

    fun reportLiveAudioFailure(message: String) {
        if (_streamState.value in setOf(
                StreamState.STREAMING,
                StreamState.PAUSED,
            )
        ) {
            _statusMessage.value = message
        }
    }

    /** Updates global metadata used for every supported provider broadcast. */
    fun updateStreamMetadata(metadata: StreamMetadata) {
        if (_streamState.value.locksConfiguration) return
        _streamMetadata.value = metadata
        persistSettings()
    }

    private fun applySettingsSnapshot(settings: AppSettings) {
        settingsSnapshot = settings
        _videoSettings.value = settings.videoSettings
        _audioSettings.value = settings.audioSettings
        _streamMetadata.value = settings.streamMetadata
    }

    private fun persistSettings() {
        val snapshot = settingsSnapshot.copy(
            videoSettings = _videoSettings.value,
            audioSettings = _audioSettings.value,
            streamMetadata = _streamMetadata.value,
        )
        settingsSnapshot = snapshot
        if (settingsStore != null) settingsSaveRequests.trySend(snapshot)
    }

    // --- Streaming ---

    /**
     * Validates that streaming can begin.
     *
     * @return null if valid, or an error message.
     */
    fun validateForStreaming(): String? {
        if (!_settingsLoaded.value) return "Settings are still loading. Try again in a moment."
        if (providerPreferenceLock.isLocked) return "Wait for destination settings to finish saving."
        val enabled = destinationRepository.getEnabledDestinations()
        if (enabled.isEmpty()) return "No enabled destinations. Add at least one destination."
        // Only an enabled provider that is being disconnected holds up Go Live.
        enabled.firstNotNullOfOrNull { destination ->
            providerOf(destination.type)?.takeIf { it in disconnectingProviders }
        }?.let { return "Wait for ${it.displayName} to finish disconnecting." }
        return null
    }

    /** Enters a deterministic busy state before any provider or permission work begins. */
    fun beginPreparing(): Boolean {
        if (_streamState.value.locksConfiguration) return false
        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Preparing stream…"
        _destinationStatuses.value = emptyMap()
        stopRequested = false
        return true
    }

    /** Returns to an actionable state when preparation is cancelled or fails. */
    fun preparationFailed(message: String, isError: Boolean = true) {
        _streamState.value = if (isError) StreamState.ERROR else StreamState.IDLE
        _statusMessage.value = message
        _isSourceSwitching.value = false
        _destinationStatuses.value = emptyMap()
        providerEndpoints = emptyMap()
    }

    /** Supplies short-lived provider ingest endpoints resolved immediately before capture. */
    fun setProviderEndpoints(endpoints: Map<DestinationType, String>) {
        providerEndpoints = endpoints
    }

    /**
     * Called after the user grants screen capture permission.
     * Prepares the service and starts streaming to all enabled destinations.
     *
     * Ignored unless [beginPreparing] accepted a Go Live request, so a stray
     * permission result can never start capture or publishing on its own.
     */
    fun startPreparedStream(resultCode: Int? = null, data: Intent? = null) {
        if (_streamState.value != StreamState.PREPARING) {
            log(Subsystems.STREAMER, LogLevel.WARNING, "Ignored stream start without a Go Live request")
            return
        }
        val service = ScreenCaptureService.instance ?: run {
            _streamState.value = StreamState.ERROR
            _statusMessage.value = "Service not available"
            log(Subsystems.SERVICE, LogLevel.ERROR, "ScreenCaptureService instance is null")
            return
        }

        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Preparing stream…"
        log(Subsystems.CAPTURE, LogLevel.INFO, "Capture permissions granted; preparing stream")

        service.connectionCallback = this

        val targets = enabledStreamTargets()
        val endpoints = targets.map(PlannedEndpoint::endpoint)
        if (endpoints.isEmpty()) {
            _streamState.value = StreamState.ERROR
            _statusMessage.value = "No stream endpoints are available"
            service.abortPreparation()
            return
        }

        // RootEncoder's MultiStream creates one RTMP client per enabled destination.
        service.configureDestinations(endpoints.size)
        val prepared = service.prepareStream(
            resultCode,
            data,
            _videoSettings.value,
            _audioSettings.value,
        )
        if (!prepared) {
            _streamState.value = StreamState.ERROR
            _statusMessage.value = "Failed to prepare capture source"
            log(Subsystems.ENCODER, LogLevel.ERROR, "Failed to prepare stream encoders")
            service.abortPreparation()
            return
        }

        log(
            Subsystems.RTMP,
            LogLevel.INFO,
            "Starting stream to ${endpoints.size} enabled destination(s)",
        )
        streamStartTimeMs = System.currentTimeMillis()

        service.bindDestinationStatusListener(
            destinationStatusListenerFor(targets.map(PlannedEndpoint::destinationId)),
        )

        if (!service.startStreams(endpoints)) {
            streamStartTimeMs = 0

            preparationFailed(
                "Failed to start all stream destinations",
            )

            service.abortPreparation()
        }
    }

    /** Keeps RTMP and audio live while replacing only the video. */
    fun pauseVideo() {
        if (_streamState.value != StreamState.STREAMING) return
        if (ScreenCaptureService.instance?.pauseVideo() == true) {
            _streamState.value = StreamState.PAUSED
            _statusMessage.value = "Video hidden — audio remains live"
            log(Subsystems.CAPTURE, LogLevel.INFO, "Video replaced with pause image")
        } else {
            _statusMessage.value = "Could not hide video"
        }
    }

    /** Restores the configured screen or camera source without reconnecting RTMP. */
    fun resumeVideo() {
        if (_streamState.value != StreamState.PAUSED) return
        if (ScreenCaptureService.instance?.resumeVideo() == true) {
            _streamState.value = StreamState.STREAMING
            _statusMessage.value = "Live"
            log(Subsystems.CAPTURE, LogLevel.INFO, "Live video restored")
        } else {
            _statusMessage.value = "Could not restore video"
        }
    }

    /** Switches the active full-frame source without reconnecting RTMP outputs. */
    fun switchLiveVideoSource(
        source: VideoSource,
        resultCode: Int? = null,
        data: Intent? = null,
    ) {
        if (_streamState.value !in setOf(StreamState.STREAMING, StreamState.PAUSED)) return
        if (_isSourceSwitching.value || source == _videoSettings.value.source) return
        val service = ScreenCaptureService.instance ?: run {
            _statusMessage.value = "Streaming service is unavailable"
            return
        }

        _isSourceSwitching.value = true
        _statusMessage.value = "Switching to ${source.displayName}…"
        viewModelScope.launch {
            try {
                val switched = withContext(Dispatchers.IO) {
                    service.switchVideoSource(source, resultCode, data)
                }
                if (_streamState.value in setOf(StreamState.STREAMING, StreamState.PAUSED)) {
                    if (switched) {
                        _videoSettings.value = _videoSettings.value.copy(source = source)
                        persistSettings()
                        _statusMessage.value = if (_streamState.value == StreamState.PAUSED) {
                            "Video hidden — ${source.displayName} selected"
                        } else {
                            "Live"
                        }
                        log(Subsystems.CAPTURE, LogLevel.INFO, "Live video source changed")
                    } else {
                        _statusMessage.value = "Could not switch video source"
                    }
                }
            } finally {
                _isSourceSwitching.value = false
            }
        }
    }

    internal fun enabledManualDestinations(): List<Destination> =
        StreamEndpointPlanner.enabledManualDestinations(
            destinationRepository.destinations.value,
        )

    internal fun enabledStreamEndpoints(): List<String> =
        enabledStreamTargets().map(PlannedEndpoint::endpoint)

    private fun enabledStreamTargets(): List<PlannedEndpoint> =
        StreamEndpointPlanner.enabledTargets(
            destinations = destinationRepository.destinations.value,
            providerEndpoints = providerEndpoints,
        )

    /**
     * Starts this session's status map with every destination connecting and returns
     * the listener for its outputs. Output indexes follow endpoint order, so each
     * index maps back to its destination. The service only delivers reports from the
     * pipeline this listener is bound to.
     */
    internal fun destinationStatusListenerFor(
        destinationIds: List<String>,
    ): (index: Int, status: DestinationConnectionStatus) -> Unit {
        _destinationStatuses.value = destinationIds.associateWith { DestinationConnectionStatus.CONNECTING }
        return { index, status ->
            destinationIds.getOrNull(index)?.let { id -> updateDestinationStatus(id, status) }
        }
    }

    /** Called from RTMP threads; ignored once the session's status map has been cleared. */
    internal fun updateDestinationStatus(destinationId: String, status: DestinationConnectionStatus) {
        _destinationStatuses.update { current ->
            if (destinationId in current) current + (destinationId to status) else current
        }
    }

    /** Stops the active stream. */
    fun stopStreaming() {
        stopRequested = true
        ScreenCaptureService.instance?.finishSession()
        _streamState.value = StreamState.STOPPED
        _statusMessage.value = "Stream stopped"
        _isSourceSwitching.value = false
        _streamingStats.value = StreamingStats()
        _destinationStatuses.value = emptyMap()
        providerEndpoints = emptyMap()
        log(Subsystems.STREAMER, LogLevel.INFO, "Stream stopped by user")
    }

    // --- Logging ---

    private fun log(subsystem: String, level: LogLevel, message: String) {
        val taggedMessage = "[$subsystem] $message"
        LOGGER.log(
            when (level) {
                LogLevel.TRACE, LogLevel.DEBUG -> Level.FINE
                LogLevel.INFO -> Level.INFO
                LogLevel.WARNING -> Level.WARNING
                LogLevel.ERROR, LogLevel.FATAL -> Level.SEVERE
            },
            taggedMessage,
        )
    }

    // --- ConnectChecker callbacks ---

    override fun onConnectionStarted(url: String) {
        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Connecting…"
        log(Subsystems.RTMP, LogLevel.INFO, "Connection started")
    }

    override fun onConnectionSuccess() {
        if (_streamState.value != StreamState.PAUSED) {
            _streamState.value = StreamState.STREAMING
            _statusMessage.value = "Live"
        }
        log(Subsystems.RTMP, LogLevel.INFO, "Connection successful — stream is live")
    }

    override fun onNewBitrate(bitrate: Long) {
        val elapsed = if (streamStartTimeMs > 0) {
            (System.currentTimeMillis() - streamStartTimeMs) / 1000
        } else 0

        _streamingStats.value = _streamingStats.value.copy(
            currentBitrate = bitrate,
            elapsedSeconds = elapsed,
        )
    }

    override fun onConnectionFailed(reason: String) {
        if (stopRequested) return
        _streamState.value = StreamState.ERROR
        _statusMessage.value = "Connection failed: $reason"
        log(Subsystems.RTMP, LogLevel.ERROR, "Connection failed: $reason")
    }

    override fun onDisconnect() {
        if (stopRequested) {
            _streamState.value = StreamState.STOPPED
            _statusMessage.value = "Stream stopped"
            return
        }
        _streamState.value = StreamState.STOPPED
        _statusMessage.value = "Disconnected"
        _streamingStats.value = StreamingStats()
        log(Subsystems.RTMP, LogLevel.WARNING, "Disconnected from server")
    }

    override fun onAuthError() {
        if (stopRequested) return
        _streamState.value = StreamState.ERROR
        _statusMessage.value = "Authentication failed"
        log(Subsystems.RTMP, LogLevel.ERROR, "Authentication error")
    }

    override fun onAuthSuccess() {
        _statusMessage.value = "Authenticated"
        log(Subsystems.RTMP, LogLevel.INFO, "Authentication successful")
    }

    // --- Utilities ---

    private var idCounter = 0L

    private fun generateId(): String = "dest-${System.currentTimeMillis()}-${idCounter++}"

    private companion object {
        const val CONFIGURATION_LOCKED_MESSAGE = "Stop streaming to change setup."
        const val READY_MESSAGE = "Ready to stream"
        const val PROVIDER_LOAD_ERROR =
            "Could not load provider destination settings. Provider destinations are off."
        val LOGGER: Logger = Logger.getLogger(StreamViewModel::class.java.name)
    }
}

/** One authorization of a provider account, created by [StreamViewModel.beginProviderConnection]. */
class ProviderConnection internal constructor(
    val provider: StreamingProvider,
    internal val generation: Long,
)
