package com.ogh.app

import com.ogh.app.data.AppSettingsStore
import com.ogh.app.data.ProviderDestinationSettings
import com.ogh.app.viewmodel.StreamViewModel
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.LatencyMode
import com.ogh.shared.domain.PrivacyStatus
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.DestinationConnectionStatus
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import java.io.IOException
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class StreamViewModelTest {

    @Test
    fun initialState_isIdle() {
        val vm = StreamViewModel()
        assertEquals(StreamState.IDLE, vm.streamState.value)
    }

    @Test
    fun initialStatusMessage_isReady() {
        val vm = StreamViewModel()
        assertEquals("Ready to stream", vm.statusMessage.value)
    }

    @Test
    fun initialDestinations_isEmpty() {
        val vm = StreamViewModel()
        assertTrue(vm.destinationRepository.destinations.value.isEmpty())
    }

    // --- Destination Management ---

    @Test
    fun addDestination_validInputs_succeeds() {
        val vm = StreamViewModel()
        val error = vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "test-key")
        assertNull(error)
        assertEquals(1, vm.destinationRepository.count())
    }

    @Test
    fun addDestination_invalidUrl_returnsError() {
        val vm = StreamViewModel()
        val error = vm.addDestination("YouTube", "http://invalid", "test-key")
        assertNotNull(error)
        assertEquals(0, vm.destinationRepository.count())
    }

    @Test
    fun addDestination_emptyName_returnsError() {
        val vm = StreamViewModel()
        val error = vm.addDestination("", "rtmp://test.com/live", "test-key")
        assertNotNull(error)
    }

    @Test
    fun addDestination_emptyKey_returnsError() {
        val vm = StreamViewModel()
        val error = vm.addDestination("Test", "rtmp://test.com/live", "")
        assertNotNull(error)
    }

    @Test
    fun removeDestination_removesCorrectly() {
        val vm = StreamViewModel()
        vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "key1")
        vm.addDestination("Twitch", "rtmp://live.twitch.tv/app", "key2")
        assertEquals(2, vm.destinationRepository.count())

        val firstId = vm.destinationRepository.destinations.value.first().id
        vm.removeDestination(firstId)
        assertEquals(1, vm.destinationRepository.count())
    }

    @Test
    fun toggleDestination_togglesEnabledState() {
        val vm = StreamViewModel()
        vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "key1")
        val id = vm.destinationRepository.destinations.value.first().id

        assertTrue(vm.destinationRepository.getById(id)!!.enabled)
        vm.toggleDestination(id)
        assertFalse(vm.destinationRepository.getById(id)!!.enabled)
        vm.toggleDestination(id)
        assertTrue(vm.destinationRepository.getById(id)!!.enabled)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerChoices_surviveRestartAndRecreationAndExcludeDisabledEndpoints() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val providers = setOf(StreamingProvider.YOUTUBE, StreamingProvider.TWITCH)
            val initial = StreamViewModel(providerSettings = store)
            initial.addDestination("Manual", "rtmps://example.com/live", "fake-key")
            val manual = initial.destinationRepository.destinations.value.single()
            initial.restoreDestinations(listOf(manual)) { providers }
            val youtube = initial.destinationRepository.destinations.value.single { it.type == DestinationType.YOUTUBE_OAUTH }
            initial.toggleDestination(youtube.id)
            runCurrent()
            initial.restoreDestinations(listOf(manual)) { providers }
            assertFalse(initial.destinationRepository.getById(youtube.id)!!.enabled)

            val restarted = StreamViewModel(providerSettings = store)
            restarted.restoreDestinations(listOf(manual)) { providers }
            restarted.setProviderEndpoints(
                mapOf(
                    DestinationType.YOUTUBE_OAUTH to "rtmps://youtube.example/live/fake",
                    DestinationType.TWITCH_OAUTH to "rtmps://twitch.example/live/fake",
                ),
            )
            assertEquals(
                listOf("rtmps://example.com/live/fake-key", "rtmps://twitch.example/live/fake"),
                restarted.enabledStreamEndpoints(),
            )
            restarted.toggleDestination(youtube.id)
            runCurrent()

            val reenabled = StreamViewModel(providerSettings = store)
            reenabled.restoreDestinations(listOf(manual)) { providers }
            assertTrue(reenabled.destinationRepository.getById(youtube.id)!!.enabled)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerChoices_disconnectResetsOnlyThatProvider() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val vm = StreamViewModel(providerSettings = store)
            val youtube = StreamingProvider.YOUTUBE
            val twitch = StreamingProvider.TWITCH
            vm.restoreDestinations(emptyList()) { setOf(youtube, twitch) }
            vm.destinationRepository.destinations.value.forEach { vm.toggleDestination(it.id) }
            runCurrent()

            vm.removeProviderDestination(twitch)
            vm.restoreDestinations(emptyList()) { setOf(youtube) }
            assertEquals(listOf(DestinationType.YOUTUBE_OAUTH), vm.destinationRepository.destinations.value.map { it.type })
            vm.addProviderDestination(twitch)
            assertEquals(
                listOf(DestinationType.TWITCH_OAUTH),
                vm.destinationRepository.getEnabledDestinations().map { it.type },
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerChoices_disableAndDisconnectFailuresAreRetryable() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val vm = StreamViewModel(providerSettings = store)
            val youtube = StreamingProvider.YOUTUBE
            val twitch = StreamingProvider.TWITCH
            store.setEnabled(twitch, false)
            vm.restoreDestinations(emptyList()) { setOf(youtube, twitch) }
            val destination = vm.destinationRepository.destinations.value.single { it.type == DestinationType.YOUTUBE_OAUTH }

            store.failWrites = true
            vm.toggleDestination(destination.id)
            runCurrent()
            assertTrue(vm.destinationRepository.getById(destination.id)!!.enabled)
            assertFalse(youtube in store.loadEnabled())
            assertTrue(vm.destinationMessages.first().contains("Could not save"))
            assertTrue(vm.statusMessage.value.orEmpty().contains("Could not save"))

            var disconnectCalls = 0
            val disconnect: suspend () -> Boolean = { disconnectCalls++; true }
            store.failWrites = false
            vm.toggleDestination(destination.id)
            runCurrent()
            assertFalse(vm.removeProviderDestination(youtube, revoke = {
                // A restart during revocation must not turn the provider on.
                assertEquals(false, store.loadEnabled()[youtube])
                false
            }))
            assertFalse(store.loadEnabled().getValue(youtube))
            assertFalse(vm.destinationRepository.getById(destination.id)!!.enabled)
            store.failWrites = true
            assertTrue(vm.removeProviderDestination(youtube, disconnect))
            assertTrue(vm.destinationMessages.first().contains("could not clear"))
            assertEquals(false, store.loadEnabled()[youtube])
            store.failWrites = false
            val restarted = StreamViewModel(providerSettings = store)
            // A partial account read must not erase the absent provider's switch.
            restarted.restoreDestinations(emptyList(), accountsLoadedSuccessfully = false) { setOf(twitch) }
            assertFalse(restarted.destinationRepository.destinations.value.single().enabled)
            assertEquals(false, store.loadEnabled()[youtube])
            restarted.restoreDestinations(emptyList()) { setOf(twitch) }
            assertFalse(youtube in store.loadEnabled())
            assertEquals(1, disconnectCalls)
            assertEquals(DestinationType.TWITCH_OAUTH, vm.destinationRepository.destinations.value.single().type)
            assertFalse(store.loadEnabled().getValue(twitch))
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerChoices_readOrEnableWriteFailureKeepsProviderOff() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings(fail = true)
            val vm = StreamViewModel(providerSettings = store)
            vm.restoreDestinations(emptyList()) { setOf(StreamingProvider.YOUTUBE) }
            val destination = vm.destinationRepository.destinations.value.single()
            assertFalse(destination.enabled)

            vm.toggleDestination(destination.id)
            runCurrent()
            assertFalse(vm.destinationRepository.destinations.value.single().enabled)
            assertTrue(vm.statusMessage.value.startsWith("Could not save"))
            var disconnected = false
            assertTrue(vm.removeProviderDestination(StreamingProvider.YOUTUBE, revoke = {
                disconnected = true
                true
            }))
            assertTrue(disconnected)
            assertTrue(vm.destinationRepository.destinations.value.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerRevocation_blocksGoLiveOnlyWhenThatProviderIsEnabled() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            store.setEnabled(StreamingProvider.YOUTUBE, false)
            val vm = StreamViewModel(providerSettings = store)
            vm.addDestination("Manual", "rtmps://example.com/live", "fake-key")
            val manual = vm.destinationRepository.destinations.value.single()
            vm.restoreDestinations(listOf(manual)) { setOf(StreamingProvider.YOUTUBE, StreamingProvider.TWITCH) }
            val revocation = CompletableDeferred<Boolean>()
            val disconnect = async {
                vm.removeProviderDestination(StreamingProvider.YOUTUBE, revoke = { revocation.await() })
            }
            runCurrent()

            // YouTube is off, so the manual and Twitch targets can go live while it is revoked.
            assertNull(vm.validateForStreaming())
            val twitch = vm.destinationRepository.destinations.value.single { it.type == DestinationType.TWITCH_OAUTH }
            vm.toggleDestination(twitch.id)
            runCurrent()
            assertFalse(vm.destinationRepository.getById(twitch.id)!!.enabled)

            revocation.complete(true)
            assertTrue(disconnect.await())
            assertTrue(vm.destinationRepository.destinations.value.none { it.type == DestinationType.YOUTUBE_OAUTH })

            val enabledRevocation = CompletableDeferred<Boolean>()
            vm.addProviderDestination(StreamingProvider.YOUTUBE)
            val second = async {
                vm.removeProviderDestination(StreamingProvider.YOUTUBE, revoke = { enabledRevocation.await() })
            }
            runCurrent()
            assertEquals("Wait for YouTube to finish disconnecting.", vm.validateForStreaming())
            enabledRevocation.complete(false)
            assertFalse(second.await())
            assertNull(vm.validateForStreaming())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerRevocation_keepsAccountThatReplacedItMeanwhile() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            store.setEnabled(StreamingProvider.TWITCH, false)
            val vm = StreamViewModel(providerSettings = store)
            vm.restoreDestinations(emptyList()) { setOf(StreamingProvider.TWITCH) }
            var storedAccount = "old"
            var forgotten = false
            val revocation = CompletableDeferred<Boolean>()
            val disconnect = async {
                vm.removeProviderDestination(
                    StreamingProvider.TWITCH,
                    revoke = { revocation.await() },
                    ownsAccount = { storedAccount == "old" },
                    forgetAccount = { forgotten = true },
                )
            }
            runCurrent()

            storedAccount = "new"
            assertTrue(vm.addProviderDestination(StreamingProvider.TWITCH) { storedAccount == "new" })
            revocation.complete(true)

            assertFalse(disconnect.await())
            assertFalse(forgotten)
            val destination = vm.destinationRepository.destinations.value.single()
            assertEquals(DestinationType.TWITCH_OAUTH, destination.type)
            assertTrue(destination.enabled)
            assertEquals(true, store.loadEnabled()[StreamingProvider.TWITCH])

            // A connection whose account was removed while it waited is not reported as connected.
            assertTrue(vm.removeProviderDestination(StreamingProvider.TWITCH))
            assertFalse(vm.addProviderDestination(StreamingProvider.TWITCH) { false })
            assertTrue(vm.destinationRepository.destinations.value.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerReplacement_lateChannelLookupStartsOnAndStaleLookupIsDropped() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            store.setEnabled(StreamingProvider.YOUTUBE, false)
            val vm = StreamViewModel(providerSettings = store)
            vm.restoreDestinations(emptyList()) { setOf(StreamingProvider.YOUTUBE) }
            var storedAccount = "old"
            val revocation = CompletableDeferred<Boolean>()
            val disconnect = async {
                vm.removeProviderDestination(
                    StreamingProvider.YOUTUBE,
                    revoke = { revocation.await() },
                    ownsAccount = { storedAccount == "old" },
                )
            }
            runCurrent()

            // A new account is stored during revocation; its channel lookup is still running.
            storedAccount = "new"
            val replacement = vm.beginProviderConnection(StreamingProvider.YOUTUBE)
            val channelLookup = CompletableDeferred<Unit>()
            val connect = async {
                channelLookup.await()
                vm.addProviderDestination(StreamingProvider.YOUTUBE, replacement) { storedAccount == "new" }
            }
            runCurrent()

            // Revocation finishes first and keeps the replacement account with the old row.
            revocation.complete(true)
            assertFalse(disconnect.await())
            runCurrent()
            assertFalse(vm.destinationRepository.destinations.value.single().enabled)

            // The late lookup must not inherit the old account's disabled switch.
            channelLookup.complete(Unit)
            assertTrue(connect.await())
            assertTrue(vm.destinationRepository.destinations.value.single().enabled)
            assertEquals(true, store.loadEnabled()[StreamingProvider.YOUTUBE])

            // A lookup superseded by a newer authorization changes nothing.
            val superseded = vm.beginProviderConnection(StreamingProvider.YOUTUBE)
            val newest = vm.beginProviderConnection(StreamingProvider.YOUTUBE)
            assertFalse(vm.isCurrentConnection(superseded))
            assertTrue(vm.isCurrentConnection(newest))
            val youtube = vm.destinationRepository.destinations.value.single()
            vm.toggleDestination(youtube.id)
            runCurrent()
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE, superseded) { true })
            assertFalse(vm.destinationRepository.getById(youtube.id)!!.enabled)
            assertEquals(false, store.loadEnabled()[StreamingProvider.YOUTUBE])
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerReplacement_switchChangedBeforeLateLookupKeepsUsersChoice() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val vm = StreamViewModel(providerSettings = store)
            vm.restoreDestinations(emptyList()) { setOf(StreamingProvider.YOUTUBE) }
            var storedAccount = "old"
            val revocation = CompletableDeferred<Boolean>()
            val disconnect = async {
                vm.removeProviderDestination(
                    StreamingProvider.YOUTUBE,
                    revoke = { revocation.await() },
                    ownsAccount = { storedAccount == "old" },
                )
            }
            runCurrent()
            storedAccount = "new"
            val replacement = vm.beginProviderConnection(StreamingProvider.YOUTUBE)
            revocation.complete(true)
            assertFalse(disconnect.await())

            // The user switches the kept destination off before the lookup finishes.
            val youtube = vm.destinationRepository.destinations.value.single()
            vm.toggleDestination(youtube.id)
            runCurrent()
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE, replacement) { storedAccount == "new" })
            assertFalse(vm.destinationRepository.getById(youtube.id)!!.enabled)
            assertEquals(false, store.loadEnabled()[StreamingProvider.YOUTUBE])
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerReconnect_afterFailedClearStartsOn() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            store.setEnabled(StreamingProvider.YOUTUBE, false)
            val vm = StreamViewModel(providerSettings = store)
            vm.restoreDestinations(emptyList()) { setOf(StreamingProvider.YOUTUBE) }
            store.failWrites = true
            assertTrue(vm.removeProviderDestination(StreamingProvider.YOUTUBE))
            assertEquals(false, store.loadEnabled()[StreamingProvider.YOUTUBE])

            store.failWrites = false
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE))
            assertTrue(vm.destinationRepository.destinations.value.single().enabled)
            assertEquals(true, store.loadEnabled()[StreamingProvider.YOUTUBE])

            val restarted = StreamViewModel(providerSettings = store)
            restarted.restoreDestinations(emptyList()) { setOf(StreamingProvider.YOUTUBE) }
            assertTrue(restarted.destinationRepository.destinations.value.single().enabled)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerSwitch_successfulRetryClearsItsSaveError() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val vm = StreamViewModel(providerSettings = store)
            vm.restoreDestinations(emptyList()) { setOf(StreamingProvider.YOUTUBE) }
            val destination = vm.destinationRepository.destinations.value.single()

            store.failWrites = true
            vm.toggleDestination(destination.id)
            runCurrent()
            assertEquals("Could not save the YouTube destination setting.", vm.statusMessage.value)

            store.failWrites = false
            vm.toggleDestination(destination.id)
            runCurrent()
            assertFalse(vm.destinationRepository.getById(destination.id)!!.enabled)
            assertEquals("Ready to stream", vm.statusMessage.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun restoreDestinations_duringSessionKeepsTheSessionsList() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val vm = StreamViewModel(providerSettings = store)
            vm.restoreDestinations(emptyList()) { setOf(StreamingProvider.YOUTUBE) }
            assertTrue(vm.beginPreparing())

            store.failReads = true
            vm.restoreDestinations(emptyList()) { setOf(StreamingProvider.YOUTUBE) }

            assertTrue(vm.destinationRepository.destinations.value.single().enabled)
            assertEquals("Preparing stream…", vm.statusMessage.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerSwitch_successfulSaveClearsRestoreReadError() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            store.failReads = true
            val vm = StreamViewModel(providerSettings = store)
            vm.restoreDestinations(emptyList()) { setOf(StreamingProvider.YOUTUBE, StreamingProvider.TWITCH) }
            val loadError = "Could not load provider destination settings. Provider destinations are off."
            assertEquals(loadError, vm.statusMessage.value)
            store.failReads = false
            val youtube = vm.destinationRepository.destinations.value.single { it.type == DestinationType.YOUTUBE_OAUTH }
            val twitch = vm.destinationRepository.destinations.value.single { it.type == DestinationType.TWITCH_OAUTH }

            // A failed save must not keep the read error to restore after a later success.
            store.failWrites = true
            vm.toggleDestination(youtube.id)
            runCurrent()
            assertEquals("Could not save the YouTube destination setting.", vm.statusMessage.value)
            store.failWrites = false
            vm.toggleDestination(youtube.id)
            runCurrent()
            assertTrue(vm.destinationRepository.getById(youtube.id)!!.enabled)
            assertEquals("Ready to stream", vm.statusMessage.value)

            // A first successful save also clears it.
            val restarted = StreamViewModel(providerSettings = FakeProviderSettings().apply { failReads = true })
            restarted.restoreDestinations(emptyList()) { setOf(StreamingProvider.TWITCH) }
            assertEquals(loadError, restarted.statusMessage.value)
            restarted.toggleDestination(twitch.id)
            runCurrent()
            assertTrue(restarted.destinationRepository.getById(twitch.id)!!.enabled)
            assertEquals("Ready to stream", restarted.statusMessage.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerConnection_laterAuthorizationKeepsNewerSwitchChoice() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val vm = StreamViewModel(providerSettings = store)
            val first = vm.beginProviderConnection(StreamingProvider.TWITCH)
            assertTrue(vm.addProviderDestination(StreamingProvider.TWITCH, first))
            val twitch = vm.destinationRepository.destinations.value.single()
            vm.toggleDestination(twitch.id)
            runCurrent()
            assertFalse(vm.destinationRepository.getById(twitch.id)!!.enabled)

            // A second pending authorization completes after the user switched Twitch off.
            val second = vm.beginProviderConnection(StreamingProvider.TWITCH)
            assertTrue(vm.addProviderDestination(StreamingProvider.TWITCH, second))
            assertFalse(vm.destinationRepository.getById(twitch.id)!!.enabled)
            assertEquals(false, store.loadEnabled()[StreamingProvider.TWITCH])
            assertTrue(vm.enabledStreamEndpoints().isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerConnection_duringSessionSavesChoiceAndShowsAfterSession() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            store.setEnabled(StreamingProvider.YOUTUBE, false)
            val vm = StreamViewModel(providerSettings = store)
            vm.addDestination("Manual", "rtmps://example.com/live", "fake-key")
            val manual = vm.destinationRepository.destinations.value.single()
            vm.restoreDestinations(listOf(manual)) { setOf(StreamingProvider.YOUTUBE) }
            var storedAccount = "old"
            val revocation = CompletableDeferred<Boolean>()
            val disconnect = async {
                vm.removeProviderDestination(
                    StreamingProvider.YOUTUBE,
                    revoke = { revocation.await() },
                    ownsAccount = { storedAccount == "old" },
                )
            }
            runCurrent()

            // YouTube is off, so a manual-only stream starts while it is revoked.
            assertNull(vm.validateForStreaming())
            assertTrue(vm.beginPreparing())
            val sessionList = vm.destinationRepository.destinations.value
            storedAccount = "new"
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE) { storedAccount == "new" })
            assertTrue(vm.addProviderDestination(StreamingProvider.TWITCH))
            assertEquals(sessionList, vm.destinationRepository.destinations.value)
            assertEquals(true, store.loadEnabled()[StreamingProvider.YOUTUBE])
            assertEquals(true, store.loadEnabled()[StreamingProvider.TWITCH])

            revocation.complete(true)
            assertFalse(disconnect.await())
            runCurrent()
            assertEquals(sessionList, vm.destinationRepository.destinations.value)

            vm.preparationFailed("Stopped", isError = false)
            runCurrent()
            val enabled = vm.destinationRepository.getEnabledDestinations().map { it.type }.toSet()
            assertEquals(
                setOf(DestinationType.RTMP_MANUAL, DestinationType.YOUTUBE_OAUTH, DestinationType.TWITCH_OAUTH),
                enabled,
            )

            val restarted = StreamViewModel(providerSettings = store)
            restarted.restoreDestinations(listOf(manual)) { setOf(StreamingProvider.YOUTUBE, StreamingProvider.TWITCH) }
            assertEquals(enabled, restarted.destinationRepository.getEnabledDestinations().map { it.type }.toSet())
        } finally {
            Dispatchers.resetMain()
        }
    }

    // --- Streaming Validation ---

    @Test
    fun validateForStreaming_noDestinations_returnsError() {
        val vm = StreamViewModel()
        assertNotNull(vm.validateForStreaming())
    }

    @Test
    fun validateForStreaming_withEnabledDestination_returnsNull() {
        val vm = StreamViewModel()
        vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "key1")
        assertNull(vm.validateForStreaming())
    }

    @Test
    fun validateForStreaming_allDisabled_returnsError() {
        val vm = StreamViewModel()
        vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "key1")
        val id = vm.destinationRepository.destinations.value.first().id
        vm.toggleDestination(id)
        assertNotNull(vm.validateForStreaming())
    }

    @Test
    fun enabledManualDestinations_returnsEveryEnabledManualTarget() = runTest {
        val vm = StreamViewModel()
        vm.addDestination("Primary", "rtmp://one.example/live", "key1")
        vm.addDestination("Backup", "rtmps://two.example/live", "key2")
        vm.addDestination("Disabled", "rtmp://three.example/live", "key3")
        vm.toggleDestination(vm.destinationRepository.destinations.value.last().id)
        vm.addProviderDestination(StreamingProvider.TWITCH)

        assertEquals(
            listOf("Primary", "Backup"),
            vm.enabledManualDestinations().map { it.name },
        )
    }

    @Test
    fun enabledStreamEndpoints_combinesManualAndResolvedProviderTargets() = runTest {
        val vm = StreamViewModel()
        vm.addDestination("Manual", "rtmp://one.example/live", "key1")
        vm.addProviderDestination(StreamingProvider.TWITCH)
        vm.setProviderEndpoints(
            mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/user-key"),
        )

        assertEquals(
            listOf(
                "rtmp://one.example/live/key1",
                "rtmp://live.twitch.tv/app/user-key",
            ),
            vm.enabledStreamEndpoints(),
        )
    }

    @Test
    fun enabledStreamEndpoints_excludesDisabledProviderTarget() = runTest {
        val vm = StreamViewModel()
        vm.addProviderDestination(StreamingProvider.TWITCH)
        val twitch = vm.destinationRepository.destinations.value.single()
        vm.toggleDestination(twitch.id)
        vm.setProviderEndpoints(
            mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/user-key"),
        )

        assertTrue(vm.enabledStreamEndpoints().isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerReplacement_failedSwitchSaveKeepsPendingReplacement() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            store.setEnabled(StreamingProvider.YOUTUBE, false)
            val vm = StreamViewModel(providerSettings = store)
            vm.restoreDestinations(emptyList()) { setOf(StreamingProvider.YOUTUBE) }
            var storedAccount = "old"
            val revocation = CompletableDeferred<Boolean>()
            val disconnect = async {
                vm.removeProviderDestination(
                    StreamingProvider.YOUTUBE,
                    revoke = { revocation.await() },
                    ownsAccount = { storedAccount == "old" },
                )
            }
            runCurrent()
            storedAccount = "new"
            val replacement = vm.beginProviderConnection(StreamingProvider.YOUTUBE)
            revocation.complete(true)
            assertFalse(disconnect.await())
            runCurrent()

            // The user's attempt to switch the row on fails to save, so it never takes effect.
            val youtube = vm.destinationRepository.destinations.value.single()
            store.failWrites = true
            vm.toggleDestination(youtube.id)
            runCurrent()
            assertFalse(vm.destinationRepository.getById(youtube.id)!!.enabled)

            // The replacement's late lookup still starts it on once storage recovers.
            store.failWrites = false
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE, replacement) { storedAccount == "new" })
            assertTrue(vm.destinationRepository.getById(youtube.id)!!.enabled)
            assertEquals(true, store.loadEnabled()[StreamingProvider.YOUTUBE])
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerConnection_deferredDuringSessionIsDroppedWhenItsAccountIsRemoved() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val vm = StreamViewModel(providerSettings = store)
            vm.addDestination("Manual", "rtmps://example.com/live", "fake-key")
            val manual = vm.destinationRepository.destinations.value.single()
            vm.restoreDestinations(listOf(manual)) { emptySet() }
            assertTrue(vm.beginPreparing())
            val sessionList = vm.destinationRepository.destinations.value

            var accountStored = true
            val connection = vm.beginProviderConnection(StreamingProvider.YOUTUBE)
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE, connection) { accountStored })
            assertEquals(sessionList, vm.destinationRepository.destinations.value)

            // A failed later authorization removes the stored account before the session ends.
            accountStored = false
            vm.preparationFailed("Stopped", isError = false)
            runCurrent()
            assertEquals(listOf(manual), vm.destinationRepository.destinations.value)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerConnection_accountRemovedDuringSwitchSaveIsNotConnected() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val vm = StreamViewModel(providerSettings = store)
            vm.restoreDestinations(emptyList()) { emptySet() }
            var accountStored = true
            val gate = CompletableDeferred<Unit>()
            store.writeGate = gate
            val connection = vm.beginProviderConnection(StreamingProvider.YOUTUBE)
            val connect = async {
                vm.addProviderDestination(StreamingProvider.YOUTUBE, connection) { accountStored }
            }
            runCurrent()

            // The account is removed while the switch save is in progress.
            accountStored = false
            gate.complete(Unit)
            assertFalse(connect.await())
            assertTrue(vm.destinationRepository.destinations.value.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun providerAccount_sameSignInIgnoresChannelDetailsAndTokenRefresh() {
        val account = ProviderAccount(StreamingProvider.YOUTUBE, "access", "refresh", 1L)
        val enriched = account.copy(userName = "Channel", channelId = "UC123")
        val refreshed = enriched.copy(accessToken = "access-2", expiresAtMs = 2L)
        val replacement = account.copy(accessToken = "other-access", refreshToken = "other-refresh")

        assertTrue(account.isSameSignIn(enriched))
        assertTrue(account.isSameSignIn(refreshed))
        assertFalse(account.isSameSignIn(replacement))
        assertFalse(account.isSameSignIn(null))
        assertFalse(account.isSameSignIn(account.copy(provider = StreamingProvider.TWITCH)))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerDisconnect_duringChannelLookupRetiresThatConnection() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            val vm = StreamViewModel(providerSettings = store)
            vm.restoreDestinations(emptyList()) { emptySet() }
            // The account is stored and offered for disconnection before its channel lookup ends.
            val connection = vm.beginProviderConnection(StreamingProvider.YOUTUBE)
            var forgotten = false
            assertTrue(
                vm.removeProviderDestination(
                    StreamingProvider.YOUTUBE,
                    forgetAccount = { forgotten = true },
                ),
            )
            assertTrue(forgotten)

            // The revoked authorization's late lookup must not publish its destination.
            assertFalse(vm.addProviderDestination(StreamingProvider.YOUTUBE, connection))
            assertTrue(vm.destinationRepository.destinations.value.isEmpty())
            assertNull(store.loadEnabled()[StreamingProvider.YOUTUBE])

            // A later authorization connects normally.
            val next = vm.beginProviderConnection(StreamingProvider.YOUTUBE)
            assertTrue(vm.addProviderDestination(StreamingProvider.YOUTUBE, next))
            assertTrue(vm.destinationRepository.destinations.value.single().enabled)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerSignIn_interruptedReconnectStartsOnAfterRestart() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            // A failed clear left the disconnected account's switch off.
            val store = FakeProviderSettings()
            store.setEnabled(StreamingProvider.YOUTUBE, false)
            store.setEnabled(StreamingProvider.TWITCH, false)
            val vm = StreamViewModel(providerSettings = store)
            vm.restoreDestinations(emptyList(), accountsLoadedSuccessfully = false) { setOf(StreamingProvider.TWITCH) }

            // A new YouTube sign-in begins; the app stops after its account is stored.
            vm.prepareProviderSignIn(StreamingProvider.YOUTUBE) { false }
            // A connected Twitch account that is not being disconnected keeps its choice.
            vm.prepareProviderSignIn(StreamingProvider.TWITCH) { true }

            val restarted = StreamViewModel(providerSettings = store)
            restarted.restoreDestinations(emptyList()) {
                setOf(StreamingProvider.YOUTUBE, StreamingProvider.TWITCH)
            }
            val enabled = restarted.destinationRepository.destinations.value.associate { it.type to it.enabled }
            assertEquals(true, enabled[DestinationType.YOUTUBE_OAUTH])
            assertEquals(false, enabled[DestinationType.TWITCH_OAUTH])
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun providerSignIn_duringFailedRevocationKeepsTheRemainingAccountsChoice() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val store = FakeProviderSettings()
            store.setEnabled(StreamingProvider.YOUTUBE, false)
            val vm = StreamViewModel(providerSettings = store)
            vm.restoreDestinations(emptyList()) { setOf(StreamingProvider.YOUTUBE) }
            val revocation = CompletableDeferred<Boolean>()
            val disconnect = async {
                vm.removeProviderDestination(StreamingProvider.YOUTUBE, revoke = { revocation.await() })
            }
            runCurrent()

            // A sign-in during revocation retires the account's switch before storing a new one.
            vm.prepareProviderSignIn(StreamingProvider.YOUTUBE) { true }
            assertNull(store.loadEnabled()[StreamingProvider.YOUTUBE])

            // Revocation fails before the new account is stored, so the old account stays as set.
            revocation.complete(false)
            assertFalse(disconnect.await())
            assertEquals(false, store.loadEnabled()[StreamingProvider.YOUTUBE])
            assertFalse(vm.destinationRepository.destinations.value.single().enabled)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun preparingSession_rejectsDestinationAndSettingsChanges() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            preparingSessionRejectsChanges()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private suspend fun preparingSessionRejectsChanges() {
        val vm = StreamViewModel()
        vm.addDestination("Primary", "rtmps://example.com/live", "key")
        val destination = vm.destinationRepository.destinations.value.single()
        val originalVideo = vm.videoSettings.value
        val originalAudio = vm.audioSettings.value
        val originalMetadata = vm.streamMetadata.value

        assertTrue(vm.beginPreparing())

        assertEquals(
            "Stop streaming to change setup.",
            vm.addDestination("Other", "rtmps://other.example/live", "key"),
        )
        assertEquals(
            "Stop streaming to change setup.",
            vm.updateDestination(
                destination.id,
                "Changed",
                destination.rtmpUrl,
                destination.streamKey,
                destination.colorHex,
            ),
        )
        assertFalse(
            vm.removeProviderDestination(
                StreamingProvider.YOUTUBE,
                revoke = { error("Must stay locked") },
                forgetAccount = { error("Must stay locked") },
            ),
        )
        assertEquals("Stop streaming to change setup.", vm.destinationMessages.first())
        vm.toggleDestination(destination.id)
        vm.removeDestination(destination.id)
        vm.addProviderDestination(StreamingProvider.YOUTUBE)
        vm.updateVideoSettings(originalVideo.copy(fps = 60))
        vm.toggleMicrophone()
        vm.toggleSystemAudio()
        vm.updateStreamMetadata(originalMetadata.copy(title = "Changed"))

        assertEquals(listOf(destination), vm.destinationRepository.destinations.value)
        assertEquals(originalVideo, vm.videoSettings.value)
        assertEquals(originalAudio, vm.audioSettings.value)
        assertEquals(originalMetadata, vm.streamMetadata.value)
    }

    @Test
    fun audioControls_toggleSourcesIndependently() {
        val vm = StreamViewModel()

        vm.toggleMicrophone()
        assertFalse(vm.audioSettings.value.enableMicrophone)
        assertTrue(vm.audioSettings.value.enableSystemAudio)

        vm.toggleSystemAudio()
        assertFalse(vm.audioSettings.value.enableMicrophone)
        assertFalse(vm.audioSettings.value.enableSystemAudio)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun rapidSettingsChanges_persistLatestSnapshotLast() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val store = DelayedFirstSaveStore()
            val vm = StreamViewModel(store)
            advanceUntilIdle()

            vm.toggleMicrophone()
            runCurrent()
            vm.toggleMicrophone()
            advanceUntilIdle()

            assertEquals(2, store.saveCount)
            assertTrue(store.persisted.audioSettings.enableMicrophone)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun stoppedSession_allowsConfigurationChangesAgain() {
        val vm = StreamViewModel()
        assertTrue(vm.beginPreparing())
        vm.stopStreaming()

        assertNull(vm.addDestination("Primary", "rtmps://example.com/live", "key"))
        assertEquals(1, vm.destinationRepository.count())
    }

    // --- State Changes ---

    @Test
    fun stopStreaming_setsStoppedState() {
        val vm = StreamViewModel()
        vm.stopStreaming()
        assertEquals(StreamState.STOPPED, vm.streamState.value)
        assertEquals("Stream stopped", vm.statusMessage.value)
    }

    @Test
    fun onConnectionSuccess_setsStreamingState() {
        val vm = StreamViewModel()
        vm.onConnectionSuccess()
        assertEquals(StreamState.STREAMING, vm.streamState.value)
    }

    @Test
    fun onConnectionFailed_setsErrorState() {
        val vm = StreamViewModel()
        vm.onConnectionFailed("timeout")
        assertEquals(StreamState.ERROR, vm.streamState.value)
    }

    @Test
    fun onDisconnect_setsStoppedState() {
        val vm = StreamViewModel()
        vm.onDisconnect()
        assertEquals(StreamState.STOPPED, vm.streamState.value)
    }

    @Test
    fun userStop_isNotOverwrittenByDisconnectCallback() {
        val vm = StreamViewModel()

        vm.stopStreaming()
        vm.onDisconnect()

        assertEquals(StreamState.STOPPED, vm.streamState.value)
        assertEquals("Stream stopped", vm.statusMessage.value)
    }

    @Test
    fun onNewBitrate_updatesStats() {
        val vm = StreamViewModel()
        vm.onNewBitrate(5000000L)
        assertEquals(5000000L, vm.streamingStats.value.currentBitrate)
    }

    @Test
    fun startPreparedStream_withoutGoLiveRequest_isIgnored() {
        val vm = StreamViewModel()
        vm.addDestination("Primary", "rtmps://example.com/live", "key")

        vm.startPreparedStream()

        assertEquals(StreamState.IDLE, vm.streamState.value)
        assertEquals("Ready to stream", vm.statusMessage.value)
    }

    @Test
    fun startPreparedStream_duringLiveSession_doesNotRestart() {
        val vm = StreamViewModel()
        vm.onConnectionSuccess()

        vm.startPreparedStream()

        assertEquals(StreamState.STREAMING, vm.streamState.value)
        assertEquals("Live", vm.statusMessage.value)
    }

    @Test
    fun permissionResults_continueGoLiveOnlyWhilePreparing() {
        assertTrue(continuesGoLive(StreamState.PREPARING))
        StreamState.entries
            .filterNot { it == StreamState.PREPARING }
            .forEach { state -> assertFalse(continuesGoLive(state), state.name) }
    }

    @Test
    fun audioPermission_isRequiredForEveryActiveAudioSource() {
        assertFalse(
            requiresRecordAudio(AudioSettings(enableMicrophone = false, enableSystemAudio = false)),
        )
        assertTrue(
            requiresRecordAudio(AudioSettings(enableMicrophone = true, enableSystemAudio = false)),
        )
        assertTrue(
            requiresRecordAudio(AudioSettings(enableMicrophone = false, enableSystemAudio = true)),
        )
        assertTrue(
            requiresRecordAudio(AudioSettings(enableMicrophone = true, enableSystemAudio = true)),
        )
    }

    @Test
    fun mediaProjection_isRequiredOnlyForScreenOrModernPlaybackAudio() {
        val noAudio = AudioSettings(enableMicrophone = false, enableSystemAudio = false)
        val playbackAudio = noAudio.copy(enableSystemAudio = true)

        assertTrue(
            requiresMediaProjection(VideoSettings(source = VideoSource.SCREEN), noAudio, 35),
        )
        assertFalse(
            requiresMediaProjection(VideoSettings(source = VideoSource.BACK_CAMERA), noAudio, 35),
        )
        assertTrue(
            requiresMediaProjection(
                VideoSettings(source = VideoSource.FRONT_CAMERA),
                playbackAudio,
                35,
            ),
        )
        assertFalse(
            requiresMediaProjection(
                VideoSettings(source = VideoSource.FRONT_CAMERA),
                playbackAudio,
                28,
            ),
        )
    }

    @Test
    fun updateStreamMetadata_replacesGlobalMetadata() {
        val vm = StreamViewModel()
        val metadata = StreamMetadata(
            title = "Launch",
            description = "Release stream",
            privacyStatus = PrivacyStatus.UNLISTED,
            latencyMode = LatencyMode.LOW,
        )

        vm.updateStreamMetadata(metadata)

        assertEquals(metadata, vm.streamMetadata.value)
    }

    @Test
    fun providerAccount_hasExactlyOneToggleableDestination() = runTest {
        val vm = StreamViewModel()

        vm.addProviderDestination(StreamingProvider.YOUTUBE)
        vm.addProviderDestination(StreamingProvider.YOUTUBE)

        assertEquals(1, vm.destinationRepository.count())
        val destination = vm.destinationRepository.destinations.value.single()
        vm.toggleDestination(destination.id)
        assertFalse(vm.destinationRepository.getById(destination.id)!!.enabled)
    }

    @Test
    fun disconnectProvider_removesItsDestinationOnly() = runTest {
        val vm = StreamViewModel()
        vm.addProviderDestination(StreamingProvider.YOUTUBE)
        vm.addProviderDestination(StreamingProvider.TWITCH)

        vm.removeProviderDestination(StreamingProvider.YOUTUBE)

        assertEquals(
            listOf("Twitch"),
            vm.destinationRepository.destinations.value.map { it.name },
        )
    }


    @Test
    fun destinationStatus_lateCallbackAfterSessionCleanupIsIgnored() {
        val vm = StreamViewModel()
        vm.beginPreparing()
        vm.preparationFailed("Encoder failed")

        vm.updateDestinationStatus("dest-1", DestinationConnectionStatus.LIVE)

        assertTrue(vm.destinationStatuses.value.isEmpty())
    }
}

private class DelayedFirstSaveStore : AppSettingsStore {
    var saveCount = 0
    var persisted = AppSettings()

    override suspend fun load(): AppSettings = AppSettings()

    override suspend fun save(settings: AppSettings) {
        saveCount += 1
        if (saveCount == 1) delay(100)
        persisted = settings
    }
}

private class FakeProviderSettings(private val fail: Boolean = false) : ProviderDestinationSettings {
    var failWrites = false
    var failReads = false
    /** When set, the next switch save waits for it before completing. */
    var writeGate: CompletableDeferred<Unit>? = null
    private val enabled = mutableMapOf<StreamingProvider, Boolean>()

    override suspend fun loadEnabled(): Map<StreamingProvider, Boolean> {
        if (fail || failReads) throw IOException("Test read error")
        return enabled.toMap()
    }

    override suspend fun setEnabled(provider: StreamingProvider, enabled: Boolean) {
        writeGate?.let { gate ->
            writeGate = null
            gate.await()
        }
        if (fail || failWrites) throw IOException("Test write error")
        this.enabled[provider] = enabled
    }

    override suspend fun clearEnabled(provider: StreamingProvider) {
        if (fail || failWrites) throw IOException("Test clear error")
        enabled.remove(provider)
    }
}
