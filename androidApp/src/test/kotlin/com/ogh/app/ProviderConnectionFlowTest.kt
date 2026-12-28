package com.ogh.app

import com.ogh.app.data.ProviderChoice
import com.ogh.app.data.ProviderDestinationSettings
import com.ogh.app.oauth.FakeTokenStorage
import com.ogh.app.oauth.PendingRemoval
import com.ogh.app.oauth.SilentTokenLog
import com.ogh.app.oauth.TokenManager
import com.ogh.app.oauth.TwitchAuthException
import com.ogh.app.oauth.TwitchDeviceAuthClient
import com.ogh.app.oauth.TwitchDeviceAuthorization
import com.ogh.app.viewmodel.StreamViewModel
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamingProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Runs Connect, sign-in completion, switch changes, Disconnect and Go Live preparation the way
 * MainActivity wires them, against the real [TokenManager] on storage with Android's
 * memory-first commit semantics ([FakeTokenStorage]). Network work is gated with
 * [CompletableDeferred]s so each interleaving is fixed, and every test checks the stored account,
 * the destination list and what a restarted process reads, not only the messages.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProviderConnectionFlowTest {

    private val scheduler = TestCoroutineScheduler()

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** Review thread 5072507397: Disconnect supersedes a sign-in whose Connect came before it. */
    @Test
    fun lateSignIn_cannotReconnectAfterADisconnectThatFollowedItsConnect() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App()
            val stored = app.signIn(provider)
            app.toggle(provider)
            val late = CompletableDeferred<ProviderAccount>()
            app.connect(provider) { late.await() }
            advanceUntilIdle()

            app.disconnect(provider)
            advanceUntilIdle()
            late.complete(account(provider))
            advanceUntilIdle()

            assertEquals(listOf(stored), app.revoked)
            assertNull(app.tokens.getAccount(provider))
            assertNull(app.row(provider))
            assertNull(app.settings.saved[provider])
            assertNull(app.restarted().tokens.getAccount(provider))
            assertEquals(listOf("Disconnected from ${provider.displayName}"), app.messagesSince(stored))
        }
    }

    /**
     * Review thread 5070736052: a sign-in whose Connect was superseded by a newer Connect never
     * replaces the newer sign-in or overrides the switch the user set for it, whether it finishes
     * late with an account or with an error.
     */
    @Test
    fun lateSignIn_cannotReplaceANewerSignInOrItsSwitch() = flowTest {
        for (provider in StreamingProvider.entries) {
            for (lateFails in listOf(false, true)) {
                val app = App()
                val late = CompletableDeferred<ProviderAccount>()
                app.connect(provider) { late.await() }
                val newer = app.signIn(provider)
                app.toggle(provider)
                advanceUntilIdle()
                assertEquals(ProviderChoice(newer.signInId, false), app.settings.saved[provider])

                if (lateFails) late.completeExceptionally(IOException("late failure")) else late.complete(account(provider))
                advanceUntilIdle()

                assertEquals(newer, app.tokens.getAccount(provider))
                assertFalse(app.row(provider)!!.enabled)
                assertEquals(ProviderChoice(newer.signInId, false), app.settings.saved[provider])
                assertEquals(listOf("Connected to ${provider.displayName}"), app.messages)
                val restarted = app.restarted()
                assertEquals(newer, restarted.tokens.getAccount(provider))
                assertFalse(restarted.row(provider)!!.enabled)
            }
        }
    }

    /**
     * Maintainer question (PR comment 8147550140): a Connect pressed while the previous sign-in is
     * being written supersedes it. The write is put back to the earlier account, nothing is
     * published or reported for it, and the newer attempt completes normally.
     */
    @Test
    fun connectPressedDuringSave_supersedesTheSignInBeingSaved() = flowTest {
        for (provider in StreamingProvider.entries) {
            for (withEarlier in listOf(true, false)) {
                val app = App()
                val earlier = if (withEarlier) app.signIn(provider).also { app.toggle(provider) } else null
                val reported = app.messages.size
                var newerAttempt: String? = null
                app.disk.beforeCommit = {
                    app.disk.beforeCommit = null
                    newerAttempt = app.vm.beginProviderSignIn(provider)
                }
                app.connect(provider) { account(provider) }
                advanceUntilIdle()

                val newerId = assertNotNull(newerAttempt)
                assertEquals(earlier, app.tokens.getAccount(provider))
                assertNull(app.tokens.pendingRemoval(provider))
                assertEquals(earlier, app.restarted().tokens.getAccount(provider))
                if (earlier == null) assertNull(app.row(provider)) else assertFalse(app.row(provider)!!.enabled)
                assertEquals(reported, app.messages.size)

                val newer = account(provider)
                app.vm.completeProviderSignIn(provider, newerId, { newer }, app.tokens::saveNewSignIn)
                advanceUntilIdle()
                assertEquals(newer, app.tokens.getAccount(provider))
                assertTrue(app.row(provider)!!.enabled)
                assertEquals("Connected to ${provider.displayName}", app.messages.last())
                assertEquals(newer, app.restarted().tokens.getAccount(provider))
            }
        }
    }

    /**
     * Maintainer question (PR comment 8147550140): a disconnect whose revocation finishes after Go
     * Live started removes the account and its switch but leaves the session's destination list
     * alone; the row goes once the session ends.
     */
    @Test
    fun disconnectFinishingDuringASession_leavesTheSessionListAlone() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App(manual = listOf(manualDestination()))
            app.signIn(provider)
            app.toggle(provider)
            val revocation = CompletableDeferred<Boolean>()
            app.revocation = revocation
            app.disconnect(provider)
            advanceUntilIdle()

            assertNull(app.vm.validateForStreaming())
            assertTrue(app.vm.beginPreparing())
            app.vm.onConnectionSuccess()
            val sessionList = app.vm.destinationRepository.destinations.value
            revocation.complete(true)
            advanceUntilIdle()

            assertNull(app.tokens.getAccount(provider))
            assertNull(app.restarted().tokens.getAccount(provider))
            assertNull(app.settings.saved[provider])
            assertEquals("Disconnected from ${provider.displayName}", app.messages.last())
            assertEquals(sessionList, app.vm.destinationRepository.destinations.value)

            app.vm.stopStreaming()
            advanceUntilIdle()
            assertNull(app.row(provider))
            assertEquals(listOf("manual"), app.vm.destinationRepository.destinations.value.map { it.id })
        }
    }

    /**
     * A sign-in that replaces the account being disconnected keeps its credentials, its
     * destination and its own switch; the old disconnect neither deletes nor overwrites it, and the
     * old sign-in's switch never applies to it.
     */
    @Test
    fun replacementDuringDisconnect_keepsTheReplacement() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App()
            val old = app.signIn(provider)
            app.toggle(provider)
            val revocation = CompletableDeferred<Boolean>()
            app.revocation = revocation
            app.disconnect(provider)
            advanceUntilIdle()

            val replacement = app.signIn(provider)
            assertTrue(app.row(provider)!!.enabled)
            revocation.complete(true)
            advanceUntilIdle()

            assertEquals(listOf(old), app.revoked)
            assertEquals(replacement, app.tokens.getAccount(provider))
            assertTrue(app.row(provider)!!.enabled)
            assertEquals(
                "${provider.displayName} was connected again during disconnection. The new connection was kept.",
                app.messages.last(),
            )
            val restarted = app.restarted()
            assertEquals(replacement, restarted.tokens.getAccount(provider))
            assertTrue(restarted.row(provider)!!.enabled)
            // The old sign-in's Off is removed on startup instead of applying to the replacement.
            assertNull(restarted.settings.saved[provider])

            restarted.toggle(provider)
            assertEquals(ProviderChoice(replacement.signInId, false), restarted.settings.saved[provider])
            assertFalse(restarted.restarted().row(provider)!!.enabled)
        }
    }

    /** A provider revocation in flight never holds the lock that Go Live checks. */
    @Test
    fun pendingRevocation_doesNotHoldUpGoLiveForOtherDestinations() = flowTest {
        val app = App(manual = listOf(manualDestination()))
        val youtube = app.signIn(StreamingProvider.YOUTUBE)
        val twitch = app.signIn(StreamingProvider.TWITCH)
        app.toggle(StreamingProvider.YOUTUBE)
        val revocation = CompletableDeferred<Boolean>()
        app.revocation = revocation
        app.disconnect(StreamingProvider.YOUTUBE)
        advanceUntilIdle()
        assertEquals(listOf(youtube), app.revoked)

        assertNull(app.vm.validateForStreaming())
        assertTrue(app.vm.beginPreparing())
        app.vm.setProviderEndpoints(
            mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/key"),
            mapOf(StreamingProvider.TWITCH to twitch.signInId),
        )
        assertEquals(
            listOf("rtmp://example.com/live/manual-key", "rtmp://live.twitch.tv/app/key"),
            app.vm.enabledStreamEndpoints(),
        )
        app.vm.startPreparedStream()
        // The sign-in check passed; only the missing capture service (no Android here) stops it.
        assertEquals("Service not available", app.vm.statusMessage.value)

        app.vm.preparationFailed("stopped", isError = false)
        revocation.complete(true)
        advanceUntilIdle()
        assertNull(app.tokens.getAccount(StreamingProvider.YOUTUBE))
        assertNull(app.row(StreamingProvider.YOUTUBE))
        assertEquals(twitch, app.tokens.getAccount(StreamingProvider.TWITCH))

        // An enabled provider that is being revoked does hold up Go Live, and only until it ends.
        val enabled = App(manual = listOf(manualDestination()))
        enabled.signIn(StreamingProvider.TWITCH)
        val slow = CompletableDeferred<Boolean>()
        enabled.revocation = slow
        enabled.disconnect(StreamingProvider.TWITCH)
        advanceUntilIdle()
        assertEquals("Wait for Twitch to finish disconnecting.", enabled.vm.validateForStreaming())
        slow.complete(false)
        advanceUntilIdle()
        assertNull(enabled.vm.validateForStreaming())
        assertTrue(enabled.row(StreamingProvider.TWITCH)!!.enabled)
    }

    /**
     * Review thread 5072507416: when removal, rollback and cleanup commits all fail, the sign-in
     * stays a pending removal that is not usable, keeps its switch and can be disconnected again
     * in the same process once storage recovers.
     */
    @Test
    fun uncommittedRemoval_staysRetryableAndFinishesWithoutRestart() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App()
            val stored = app.signIn(provider)
            app.toggle(provider)

            app.disk.commitsToFail = 3
            app.disconnect(provider)
            advanceUntilIdle()

            assertEquals("Could not remove the ${provider.displayName} account. Try again.", app.messages.last())
            assertNull(app.tokens.getAccount(provider))
            assertEquals(PendingRemoval(stored.signInId, null), app.tokens.pendingRemoval(provider))
            assertNull(app.row(provider))
            assertEquals(ProviderChoice(stored.signInId, false), app.settings.saved[provider])
            // A restart now finds the record that never left disk, with its own switch.
            val beforeRecovery = app.restarted()
            assertEquals(stored, beforeRecovery.tokens.getAccount(provider))
            assertFalse(beforeRecovery.row(provider)!!.enabled)

            app.disconnect(provider)
            advanceUntilIdle()

            // Its access was revoked by the first attempt; the retry only finishes the removal.
            assertEquals(listOf(stored), app.revoked)
            assertEquals("Disconnected from ${provider.displayName}", app.messages.last())
            assertNull(app.tokens.pendingRemoval(provider))
            assertNull(app.settings.saved[provider])
            val restarted = app.restarted()
            assertNull(restarted.tokens.getAccount(provider))
            assertNull(restarted.row(provider))
        }
    }

    /**
     * Known gap (a226ed8): a replacement whose save and recovery fail drops the earlier account
     * without revoking it. Disconnecting the pending removal revokes those tokens.
     */
    @Test
    fun failedReplacementSave_earlierSignInIsRevokedWhenDisconnected() = flowTest {
        for (provider in StreamingProvider.entries) {
            for (failedCommits in listOf(2, 3)) {
                val app = App()
                val earlier = app.signIn(provider)
                app.toggle(provider)

                app.disk.commitsToFail = failedCommits
                app.signIn(provider, expectStored = false)

                assertEquals("Secure account storage is unavailable", app.messages.last())
                assertNull(app.tokens.getAccount(provider))
                assertEquals(PendingRemoval(earlier.signInId, earlier), app.tokens.pendingRemoval(provider))
                assertNull(app.row(provider))
                assertEquals(ProviderChoice(earlier.signInId, false), app.settings.saved[provider])

                app.disconnect(provider)
                advanceUntilIdle()

                assertEquals(listOf(earlier), app.revoked)
                assertEquals("Disconnected from ${provider.displayName}", app.messages.last())
                assertNull(app.tokens.pendingRemoval(provider))
                assertNull(app.settings.saved[provider])
                assertNull(app.restarted().tokens.getAccount(provider))
            }
        }
    }

    /** Cancellation is rethrown and never reported, and leaves nothing half done. */
    @Test
    fun cancelledSignInAndDisconnect_reportNothingAndStayRetryable() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App()
            val cancelled = app.connect(provider) { throw CancellationException("cancelled") }
            advanceUntilIdle()
            assertTrue(cancelled.isCancelled)
            assertNull(app.tokens.getAccount(provider))
            assertTrue(app.messages.isEmpty())

            val stored = app.signIn(provider)
            app.revokeError = CancellationException("cancelled")
            val disconnect = assertNotNull(app.disconnect(provider))
            advanceUntilIdle()
            assertTrue(disconnect.isCancelled)
            assertEquals(stored, app.tokens.getAccount(provider))
            assertTrue(app.row(provider)!!.enabled)
            assertEquals(listOf("Connected to ${provider.displayName}"), app.messages)

            app.revokeError = null
            app.disconnect(provider)
            advanceUntilIdle()
            assertNull(app.tokens.getAccount(provider))
            assertEquals("Disconnected from ${provider.displayName}", app.messages.last())
        }
    }

    /**
     * A switch that could not be cleared, or switches that could not be read, never carry into a
     * new connection.
     */
    @Test
    fun staleOrUnreadableSwitches_doNotCarryIntoANewConnection() = flowTest {
        for (provider in StreamingProvider.entries) {
            val app = App()
            val old = app.signIn(provider)
            app.toggle(provider)
            app.settings.failWrites = true
            app.disconnect(provider)
            advanceUntilIdle()
            assertNull(app.tokens.getAccount(provider))
            assertEquals(ProviderChoice(old.signInId, false), app.settings.saved[provider])

            app.settings.failWrites = false
            app.signIn(provider)
            assertTrue(app.row(provider)!!.enabled)
            val restarted = app.restarted()
            assertTrue(restarted.row(provider)!!.enabled)
            assertNull(restarted.settings.saved[provider])

            // Unreadable switches keep every restored provider off, but a new sign-in starts on.
            restarted.toggle(provider)
            val unreadable = restarted.restarted(failReads = true)
            assertFalse(unreadable.row(provider)!!.enabled)
            unreadable.signIn(provider)
            assertTrue(unreadable.row(provider)!!.enabled)
        }
    }

    /**
     * A successful switch save clears its own save error, but not a newer unrelated message, and
     * Activity recreation during a session keeps the session's list despite a read error.
     */
    @Test
    fun saveErrorsAndRecreation_keepTheRightState() = flowTest {
        val app = App()
        app.signIn(StreamingProvider.YOUTUBE)
        app.signIn(StreamingProvider.TWITCH)
        app.settings.failWrites = true
        app.toggle(StreamingProvider.YOUTUBE)
        assertEquals("Could not save the YouTube destination setting.", app.vm.statusMessage.value)
        app.settings.failWrites = false
        app.toggle(StreamingProvider.YOUTUBE)
        assertEquals("Ready to stream", app.vm.statusMessage.value)

        app.settings.failWrites = true
        app.toggle(StreamingProvider.YOUTUBE)
        app.settings.failClears = true
        app.settings.failWrites = false
        app.disconnect(StreamingProvider.TWITCH)
        advanceUntilIdle()
        val newer = "Disconnected from Twitch but could not clear its switch. Will retry on startup."
        assertEquals(newer, app.vm.statusMessage.value)
        app.toggle(StreamingProvider.YOUTUBE)
        assertTrue(app.row(StreamingProvider.YOUTUBE)!!.enabled)
        assertEquals(newer, app.vm.statusMessage.value)

        assertTrue(app.vm.beginPreparing())
        app.vm.onConnectionSuccess()
        val sessionList = app.vm.destinationRepository.destinations.value
        app.settings.failReads = true
        app.vm.restoreDestinations(emptyList(), app.tokens.accountsLoadedSuccessfully)
        assertEquals(StreamState.STREAMING, app.vm.streamState.value)
        assertEquals(sessionList, app.vm.destinationRepository.destinations.value)
        assertEquals("Live", app.vm.statusMessage.value)
    }

    /**
     * Review thread 5073734128: a sign-in superseded during its save never becomes the account
     * after a restart, whether the process dies between its write and its cleanup, before an
     * unsuperseded sign-in is accepted, or the cleanup fails or throws. Its pending record comes
     * back as a pending removal: never usable, never shown as a destination, and revocable.
     */
    @Test
    fun interruptedSave_neverComesBackAsTheAccountAfterRestart() = flowTest {
        for (provider in StreamingProvider.entries) {
            for (mode in listOf("crash", "crash before acceptance", "failed cleanup", "thrown cleanup")) {
                val app = App()
                val earlier = app.signIn(provider)
                app.toggle(provider)
                val reported = app.messages.size
                var commits = 0
                // What reached disk when the process died, read by a new process afterwards.
                var crashed: Pair<FakeTokenStorage, FlowSettings>? = null
                app.disk.beforeCommit = {
                    commits += 1
                    when (commits) {
                        // The pending write: a Connect pressed now supersedes the sign-in.
                        1 -> {
                            if (mode != "crash before acceptance") app.vm.beginProviderSignIn(provider)
                            if (mode == "thrown cleanup") app.disk.failEncryption = true
                        }
                        // The cleanup, or the acceptance of a sign-in that was not superseded.
                        2 -> {
                            if (mode.startsWith("crash")) crashed = app.disk.restarted() to app.settings.copy()
                            if (mode == "failed cleanup") app.disk.commitsToFail = 1
                        }
                    }
                }
                val signIn = account(provider)
                app.connect(provider) { signIn }
                advanceUntilIdle()
                app.disk.beforeCommit = null
                app.disk.failEncryption = false

                if (mode == "crash before acceptance") {
                    assertEquals(signIn, app.tokens.getAccount(provider))
                } else {
                    assertEquals(earlier, app.tokens.getAccount(provider))
                    assertEquals(reported, app.messages.size)
                }
                val restarted = crashed?.let { (disk, settings) -> App(disk, settings) } ?: app.restarted()
                assertEquals(earlier, restarted.tokens.getAccount(provider), mode)
                assertFalse(restarted.row(provider)!!.enabled, mode)
                assertEquals(PendingRemoval(signIn.signInId, signIn), restarted.tokens.pendingRemoval(provider), mode)
                // Platforms shows "Removal not finished" beside the stored account.
                assertTrue(provider in restarted.tokens.pendingRemovals.value, mode)

                // Disconnect first finishes the unfinished sign-in and leaves the account alone,
                // then removes the account, revoking each.
                restarted.disconnect(provider)
                advanceUntilIdle()
                assertEquals(listOf(signIn), restarted.revoked, mode)
                assertEquals("Finished removing an earlier ${provider.displayName} sign-in", restarted.messages.last(), mode)
                assertEquals(earlier, restarted.tokens.getAccount(provider), mode)
                assertNotNull(restarted.row(provider), mode)
                assertNull(restarted.tokens.pendingRemoval(provider), mode)
                assertEquals(ProviderChoice(earlier.signInId, false), restarted.settings.saved[provider], mode)
                restarted.disconnect(provider)
                advanceUntilIdle()
                assertEquals(listOf(signIn, earlier), restarted.revoked, mode)
                assertNull(restarted.tokens.getAccount(provider))
                assertNull(restarted.row(provider))
                assertNull(restarted.tokens.pendingRemoval(provider))
                val clean = restarted.restarted()
                assertNull(clean.tokens.getAccount(provider))
                assertNull(clean.tokens.pendingRemoval(provider))
            }
        }
    }

    /**
     * Review thread 5073734113: Connect stays available while a Twitch device code is requested,
     * so a code returned for a Connect that a later Connect or a disconnect superseded, which
     * could never complete, is not opened or shown, and its failure is not reported. The current
     * attempt's code is shown.
     */
    @Test
    fun lateTwitchDeviceCode_fromASupersededConnectIsNotShown() = flowTest {
        val provider = StreamingProvider.TWITCH
        for (supersededBy in listOf("connect", "disconnect")) {
            for (fails in listOf(false, true)) {
                val app = App()
                app.signIn(provider)
                val shown = mutableListOf<String>()
                val failures = mutableListOf<String>()
                val late = CompletableDeferred<TwitchDeviceAuthorization>()
                val first = app.vm.beginProviderSignIn(provider)
                val request = async {
                    requestTwitchDeviceCode(
                        isCurrent = { app.vm.isCurrentSignIn(provider, first) },
                        request = { late.await() },
                        present = { shown += it.userCode },
                        reportFailure = { failures += it },
                    )
                }
                advanceUntilIdle()

                if (supersededBy == "connect") app.vm.beginProviderSignIn(provider) else app.disconnect(provider)
                advanceUntilIdle()
                if (fails) late.completeExceptionally(IOException("late failure")) else late.complete(deviceCode("LATE"))

                assertNull(request.await())
                assertEquals(emptyList(), shown)
                assertEquals(emptyList(), failures)
            }
        }

        // The current attempt shows its code, or reports its failure.
        val app = App()
        val shown = mutableListOf<String>()
        val failures = mutableListOf<String>()
        val attempt = app.vm.beginProviderSignIn(provider)
        val code = deviceCode("CURRENT")
        assertEquals(
            code,
            requestTwitchDeviceCode({ app.vm.isCurrentSignIn(provider, attempt) }, { code }, { shown += it.userCode }, { failures += it }),
        )
        assertNull(
            requestTwitchDeviceCode({ app.vm.isCurrentSignIn(provider, attempt) }, { throw IOException("offline") }, { shown += it.userCode }, { failures += it }),
        )
        assertEquals(listOf("CURRENT"), shown)
        assertEquals(listOf("offline"), failures)
    }

    /**
     * Review thread 5073734121: when the wait for the capture service is cancelled, such as when
     * the Activity is destroyed, preparation returns to idle with no error so Go Live can be
     * pressed again, and the cancellation is rethrown. A wait that already started the stream is
     * left alone.
     */
    @Test
    fun cancelledServiceWait_returnsPreparationToIdleAndRethrows() = flowTest {
        val app = App(manual = listOf(manualDestination()))
        assertTrue(app.vm.beginPreparing())
        var started = false
        var thrown: Throwable? = null
        val wait = launch {
            try {
                startWhenServiceReady(app.vm, serviceReady = { false }, attempts = 30, pollMs = 100) { started = true }
            } catch (e: CancellationException) {
                thrown = e
                throw e
            }
        }
        advanceTimeBy(250)
        assertEquals(StreamState.PREPARING, app.vm.streamState.value)

        wait.cancel()
        advanceUntilIdle()

        assertTrue(thrown is CancellationException)
        assertTrue(wait.isCancelled)
        assertFalse(started)
        assertEquals(StreamState.IDLE, app.vm.streamState.value)
        assertEquals("Stream preparation was interrupted. Go Live again.", app.vm.statusMessage.value)
        assertTrue(app.vm.beginPreparing())

        // Once the stream started, a later cancellation does not reset it.
        var ready = false
        val live = launch {
            startWhenServiceReady(app.vm, serviceReady = { ready }, attempts = 30, pollMs = 100) {
                app.vm.onConnectionSuccess()
            }
            awaitCancellation()
        }
        advanceTimeBy(150)
        ready = true
        advanceTimeBy(150)
        assertEquals(StreamState.STREAMING, app.vm.streamState.value)
        live.cancel()
        advanceUntilIdle()
        assertEquals(StreamState.STREAMING, app.vm.streamState.value)

        // A service that never starts is still a failure for the caller to report.
        app.vm.stopStreaming()
        advanceUntilIdle()
        assertTrue(app.vm.beginPreparing())
        val result = async { startWhenServiceReady(app.vm, { false }, attempts = 3, pollMs = 100) { started = true } }
        advanceUntilIdle()
        assertFalse(result.await())
        assertFalse(started)
    }

    /**
     * Review thread 5074887445: when the wait for the capture service is cancelled, the service
     * started for that preparation is stopped too, so its foreground notification does not stay.
     * A wait that started the stream, or that gave up, leaves stopping to its caller.
     */
    @Test
    fun cancelledServiceWait_stopsTheServiceItStarted() = flowTest {
        val app = App(manual = listOf(manualDestination()))
        assertTrue(app.vm.beginPreparing())
        var stopped = 0
        val wait = launch {
            startWhenServiceReady(app.vm, { false }, attempts = 30, pollMs = 100, onCancelled = { stopped += 1 }) {}
        }
        advanceTimeBy(250)
        assertEquals(0, stopped)

        wait.cancel()
        advanceUntilIdle()

        assertEquals(1, stopped)
        assertEquals(StreamState.IDLE, app.vm.streamState.value)
        assertTrue(app.vm.beginPreparing())
        val started = async {
            startWhenServiceReady(app.vm, { true }, attempts = 3, pollMs = 100, onCancelled = { stopped += 1 }) {}
        }
        val gaveUp = async {
            startWhenServiceReady(app.vm, { false }, attempts = 3, pollMs = 100, onCancelled = { stopped += 1 }) {}
        }
        advanceUntilIdle()
        assertTrue(started.await())
        assertFalse(gaveUp.await())
        assertEquals(1, stopped)
    }

    /**
     * Review thread 5074887510: cancelling endpoint resolution while it waits for a YouTube token
     * refresh ends the wait at once, returns preparation to idle with no error and rethrows the
     * cancellation; the refresh's late answer is ignored. A refresh that answers still returns
     * its tokens or its failure.
     */
    @Test
    fun cancelledYouTubeRefreshWait_returnsPreparationToIdleAndRethrows() = flowTest {
        val app = App(manual = listOf(manualDestination()))
        assertTrue(app.vm.beginPreparing())
        val stale = account(StreamingProvider.YOUTUBE)
        var lateAnswer: ((String, Long) -> Unit)? = null
        var thrown: Throwable? = null
        val resolving = launch {
            try {
                resolveForGoLive(app.vm) {
                    awaitYouTubeRefresh(stale) { _, onSuccess, _ -> lateAnswer = onSuccess }
                }
            } catch (e: CancellationException) {
                thrown = e
                throw e
            }
        }
        advanceUntilIdle()
        assertNotNull(lateAnswer)
        assertEquals(StreamState.PREPARING, app.vm.streamState.value)

        resolving.cancel()
        advanceUntilIdle()
        val endedOnCancel = resolving.isCompleted
        val stateOnCancel = app.vm.streamState.value
        // Answers a wait that cancellation could not end, so the test finishes either way.
        lateAnswer!!("late-access", 9L)
        advanceUntilIdle()

        assertTrue(endedOnCancel)
        assertEquals(StreamState.IDLE, stateOnCancel)
        assertTrue(thrown is CancellationException)
        assertEquals("Stream preparation was interrupted. Go Live again.", app.vm.statusMessage.value)
        assertTrue(app.vm.beginPreparing())
        val refreshed = async {
            resolveForGoLive(app.vm) { awaitYouTubeRefresh(stale) { _, onSuccess, _ -> onSuccess("fresh", 5L) } }
        }
        val failed = async {
            resolveForGoLive(app.vm) { awaitYouTubeRefresh(stale) { _, _, onError -> onError("expired") } }
        }
        advanceUntilIdle()
        assertEquals(stale.copy(accessToken = "fresh", expiresAtMs = 5L), refreshed.await().getOrThrow())
        assertEquals("expired", failed.await().exceptionOrNull()?.message)
    }

    /**
     * Review thread 5074887500 (and 5073734133): Disconnect renews a rejected Twitch access token,
     * the save of the renewed tokens fails, and revoking them fails too. The renewed tokens are
     * kept in memory as the ones to revoke, Platforms shows "Removal not finished", and the retry
     * revokes them, not the consumed ones: in the same process while storage still fails, and
     * after a restart once the retry wrote them.
     */
    @Test
    fun failedSaveOfRenewedTwitchTokens_thenFailedRevocation_isRetriedWithThem() = flowTest {
        val provider = StreamingProvider.TWITCH
        for (restart in listOf(false, true)) {
            val server = MockWebServer().apply { start() }
            try {
                val app = App(twitch = twitchClient(server))
                val stored = app.signIn(provider)
                app.toggle(provider)
                server.enqueue(twitchJson(INVALID_TOKEN, 400))
                server.enqueue(twitchJson(REFRESHED_TOKEN, 200))
                server.enqueue(MockResponse().setResponseCode(503))
                app.disk.commitsToFail = 1

                app.disconnect(provider)
                advanceUntilIdle()

                val renewed = stored.copy(
                    accessToken = "new-access-token",
                    refreshToken = "new-refresh-token",
                    expiresAtMs = 1_000L + 3_600_000L,
                )
                assertEquals("Could not revoke Twitch access. Check your connection and try again.", app.messages.last())
                assertEquals(stored, app.tokens.getAccount(provider))
                assertEquals(renewed, app.tokens.tokensToRevoke(provider, stored.signInId))
                assertTrue(provider in app.tokens.pendingRemovals.value)
                assertNotNull(app.row(provider))
                assertEquals(
                    listOf(revokeBody(stored.accessToken), refreshBody(stored.refreshToken!!), revokeBody("new-access-token")),
                    List(3) { server.takeRequest().body.readUtf8() },
                )

                val retrying = if (restart) {
                    // The retry writes the renewed tokens first; its revocation fails again.
                    server.enqueue(MockResponse().setResponseCode(503))
                    app.disconnect(provider)
                    advanceUntilIdle()
                    assertEquals(revokeBody("new-access-token"), server.takeRequest().body.readUtf8())
                    assertEquals(renewed, app.tokens.getAccount(provider))
                    app.restarted().also { assertEquals(renewed, it.tokens.tokensToRevoke(provider, stored.signInId)) }
                } else {
                    // Storage still fails when the retry writes them, so they are revoked from memory.
                    app.disk.commitsToFail = 1
                    app
                }
                server.enqueue(MockResponse().setResponseCode(200))
                retrying.disconnect(provider)
                advanceUntilIdle()

                assertEquals(revokeBody("new-access-token"), server.takeRequest().body.readUtf8())
                assertEquals("Disconnected from Twitch", retrying.messages.last())
                assertNull(retrying.tokens.getAccount(provider))
                assertTrue(retrying.tokens.pendingRemovals.value.isEmpty())
                assertNull(retrying.row(provider))
                assertNull(retrying.settings.saved[provider])
                val clean = retrying.restarted()
                assertNull(clean.tokens.getAccount(provider))
                assertTrue(clean.tokens.pendingRemovals.value.isEmpty())
            } finally {
                server.shutdown()
            }
        }
    }

    /**
     * Review architecture finding (f04c659, major): a new Twitch sign-in replaces the account
     * while its Disconnect renews the rejected tokens. The renewed tokens are kept as a pending
     * removal of their own, never written over the replacement, and when revoking them fails,
     * the next Disconnect revokes them, before and after a restart, while the replacement keeps
     * its account and destination. When that revocation succeeds, nothing of the old sign-in is
     * left.
     */
    @Test
    fun renewedTokensOfATwitchSignInReplacedDuringDisconnect_areRevokedWithoutTheReplacement() = flowTest {
        val provider = StreamingProvider.TWITCH
        for (mode in listOf("retry", "retry after restart", "revoked")) {
            val server = MockWebServer().apply { start() }
            try {
                val app = App(twitch = twitchClient(server))
                val earlier = app.signIn(provider)
                val kept = CompletableDeferred<Unit>()
                app.beforeKeep = kept
                server.enqueue(twitchJson(INVALID_TOKEN, 400))
                server.enqueue(twitchJson(REFRESHED_TOKEN, 200))
                server.enqueue(MockResponse().setResponseCode(if (mode == "revoked") 200 else 503))
                app.disconnect(provider)
                advanceUntilIdle()

                val replacement = app.signIn(provider)
                kept.complete(Unit)
                advanceUntilIdle()
                app.beforeKeep = null

                val renewed = earlier.copy(
                    accessToken = "new-access-token",
                    refreshToken = "new-refresh-token",
                    expiresAtMs = 1_000L + 3_600_000L,
                )
                repeat(3) { server.takeRequest() }
                assertEquals(replacement, app.tokens.getAccount(provider), mode)
                assertTrue(app.row(provider)!!.enabled, mode)
                if (mode == "revoked") {
                    assertEquals(
                        "Twitch was connected again during disconnection. The new connection was kept.",
                        app.messages.last(),
                    )
                    assertTrue(app.tokens.pendingRemovals.value.isEmpty(), mode)
                    assertTrue(app.restarted().tokens.pendingRemovals.value.isEmpty(), mode)
                    continue
                }
                assertEquals(listOf(PendingRemoval(earlier.signInId, renewed)), app.tokens.pendingRemovalsOf(provider), mode)

                val retrying = if (mode == "retry after restart") app.restarted() else app
                assertEquals(listOf(PendingRemoval(earlier.signInId, renewed)), retrying.tokens.pendingRemovalsOf(provider), mode)
                server.enqueue(MockResponse().setResponseCode(200))
                retrying.disconnect(provider)
                advanceUntilIdle()

                assertEquals(revokeBody("new-access-token"), server.takeRequest().body.readUtf8(), mode)
                assertEquals("Finished removing an earlier Twitch sign-in", retrying.messages.last(), mode)
                assertEquals(replacement, retrying.tokens.getAccount(provider), mode)
                assertTrue(retrying.row(provider)!!.enabled, mode)
                assertTrue(retrying.tokens.pendingRemovals.value.isEmpty(), mode)
                val clean = retrying.restarted()
                assertEquals(replacement, clean.tokens.getAccount(provider), mode)
                assertTrue(clean.row(provider)!!.enabled, mode)
                assertTrue(clean.tokens.pendingRemovals.value.isEmpty(), mode)
            } finally {
                server.shutdown()
            }
        }
    }

    private fun twitchClient(server: MockWebServer): TwitchDeviceAuthClient {
        val baseUrl = server.url("/").toString().removeSuffix("/")
        return TwitchDeviceAuthClient(nowMs = { 1_000L }, identityBaseUrl = baseUrl, helixBaseUrl = baseUrl)
    }

    private fun twitchJson(body: String, code: Int) = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun revokeBody(accessToken: String) = "client_id=$TWITCH_CLIENT_ID&token=$accessToken"

    private fun refreshBody(refreshToken: String) =
        "client_id=$TWITCH_CLIENT_ID&grant_type=refresh_token&refresh_token=$refreshToken"

    private fun deviceCode(userCode: String) = TwitchDeviceAuthorization(
        deviceCode = "device-$userCode",
        userCode = userCode,
        verificationUri = "https://www.twitch.tv/activate",
        expiresInSeconds = 1800,
        intervalSeconds = 0,
    )

    private fun flowTest(body: suspend TestScope.() -> Unit) = runTest(scheduler) { body() }

    private var lastAccount = 0

    private fun account(provider: StreamingProvider): ProviderAccount {
        val n = ++lastAccount
        return ProviderAccount(provider, "access-$n", "refresh-$n", Long.MAX_VALUE, "user-$n", "channel-$n")
    }

    private fun manualDestination() = Destination(
        id = "manual",
        name = "Manual",
        rtmpUrl = "rtmp://example.com/live",
        streamKey = "manual-key",
    )

    /**
     * One process: the account store, the view model and the switch settings, wired as
     * MainActivity wires them. [restarted] is a new process reading only what reached disk.
     */
    private inner class App(
        val disk: FakeTokenStorage = FakeTokenStorage(),
        val settings: FlowSettings = FlowSettings(),
        val manual: List<Destination> = emptyList(),
        /** Revokes Twitch sign-ins over HTTP as MainActivity does, instead of the gated stand-in. */
        val twitch: TwitchDeviceAuthClient? = null,
    ) {
        val tokens = TokenManager(disk, StandardTestDispatcher(scheduler), SilentTokenLog)
        val vm = StreamViewModel(providerSettings = settings).apply {
            attachAccounts { tokens.getAccount(it)?.signInId }
        }
        val messages = mutableListOf<String>()
        val revoked = mutableListOf<ProviderAccount>()
        var revocation: CompletableDeferred<Boolean>? = null
        var revokeError: Throwable? = null
        /** Holds a Twitch revocation after its refresh renewed the tokens, before they are kept. */
        var beforeKeep: CompletableDeferred<Unit>? = null

        init {
            val scope = CoroutineScope(StandardTestDispatcher(scheduler) + SupervisorJob())
            scope.launch { vm.destinationMessages.collect { messages += it } }
            scope.launch { vm.restoreDestinations(manual, tokens.accountsLoadedSuccessfully) }
            scheduler.advanceUntilIdle()
        }

        /** Presses Connect, then hands the sign-in result to the view model. */
        fun connect(provider: StreamingProvider, resolve: suspend () -> ProviderAccount): Job =
            vm.completeProviderSignIn(
                provider,
                vm.beginProviderSignIn(provider),
                resolveAccount = { resolve() },
                saveAccount = tokens::saveNewSignIn,
            )

        /** Connects a new sign-in of [provider] and waits for it. */
        fun signIn(provider: StreamingProvider, expectStored: Boolean = true): ProviderAccount {
            val account = account(provider)
            connect(provider) { account }
            scheduler.advanceUntilIdle()
            if (expectStored) assertEquals(account, tokens.getAccount(provider))
            return account
        }

        fun disconnect(provider: StreamingProvider): Job? =
            startProviderDisconnect(vm, tokens, provider) { account ->
                revoked += account
                val client = twitch
                if (client != null && provider == StreamingProvider.TWITCH) {
                    try {
                        client.revokeAccount(TWITCH_CLIENT_ID, account) { rotated ->
                            beforeKeep?.await()
                            tokens.retainRotatedTokens(rotated)
                        }
                        true
                    } catch (_: TwitchAuthException) {
                        false
                    }
                } else {
                    revokeError?.let { throw it }
                    revocation?.await() ?: true
                }
            }

        fun toggle(provider: StreamingProvider) {
            vm.toggleDestination(assertNotNull(row(provider)).id)
            scheduler.advanceUntilIdle()
        }

        fun row(provider: StreamingProvider): Destination? =
            vm.destinationRepository.destinations.value.firstOrNull {
                it.type == when (provider) {
                    StreamingProvider.YOUTUBE -> DestinationType.YOUTUBE_OAUTH
                    StreamingProvider.TWITCH -> DestinationType.TWITCH_OAUTH
                }
            }

        /** Messages after the sign-in of [account] reported its connection. */
        fun messagesSince(account: ProviderAccount): List<String> =
            messages.drop(messages.indexOf("Connected to ${account.provider.displayName}") + 1)

        fun restarted(failReads: Boolean = false) = App(
            disk = disk.restarted(),
            settings = settings.copy().also { it.failReads = failReads },
            manual = manual,
            twitch = twitch,
        )
    }

    /** DataStore stand-in for the switch settings; [saved] is what is persisted. */
    private class FlowSettings : ProviderDestinationSettings {
        val saved = mutableMapOf<StreamingProvider, ProviderChoice>()
        var failReads = false
        var failWrites = false
        var failClears = false

        fun copy() = FlowSettings().also { it.saved.putAll(saved) }

        override suspend fun loadEnabled(): Map<StreamingProvider, ProviderChoice> {
            if (failReads) throw IOException("Test read error")
            return saved.toMap()
        }

        override suspend fun setEnabled(provider: StreamingProvider, signInId: String, enabled: Boolean) {
            if (failWrites) throw IOException("Test write error")
            saved[provider] = ProviderChoice(signInId, enabled)
        }

        override suspend fun clearEnabled(provider: StreamingProvider) {
            if (failWrites || failClears) throw IOException("Test clear error")
            saved.remove(provider)
        }
    }

    private companion object {
        const val TWITCH_CLIENT_ID = "public-client"
        const val INVALID_TOKEN = """{"status":400,"message":"Invalid token"}"""
        const val REFRESHED_TOKEN =
            """{"access_token":"new-access-token","expires_in":3600,"refresh_token":"new-refresh-token"}"""
    }
}
