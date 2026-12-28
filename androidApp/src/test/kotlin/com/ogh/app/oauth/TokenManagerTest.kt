package com.ogh.app.oauth

import com.ogh.app.data.ProviderChoice
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TokenManagerTest {

    private val youtube = StreamingProvider.YOUTUBE
    private val twitch = StreamingProvider.TWITCH

    /** Review thread 5069106984: the whole state, sign-in ID included, is on disk once saved. */
    @Test
    fun savedSignIn_isDurableAndSurvivesRestart() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val account = ProviderAccount(youtube, "access", "refresh", 1L, "Channel", "UC1")

        assertTrue(tokens.saveNewSignIn(account))

        assertEquals(account, tokens.getAccount(youtube))
        assertEquals(account, tokenManager(disk.restarted()).getAccount(youtube))
        assertEquals(setOf("provider_state_YOUTUBE"), disk.restarted().keys())
    }

    /**
     * Review thread 5069106984: Android applies a failed commit in memory and the next commit
     * writes it. A failed write leaves the previous state, also once a later write of another
     * provider commits, and also when it throws.
     */
    @Test
    fun failedWrite_leavesThePreviousStateEvenWhenALaterCommitWritesMemory() = runTest {
        for (mode in listOf("fails", "fails twice", "throws")) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val earlier = ProviderAccount(twitch, "a1", "r1", 1L)
            assertTrue(tokens.saveNewSignIn(earlier))

            when (mode) {
                "fails" -> disk.commitsToFail = 1
                "fails twice" -> disk.commitsToFail = 2
                "throws" -> disk.writesToThrow = 1
            }
            assertFalse(tokens.saveNewSignIn(ProviderAccount(twitch, "a2", "r2", 1L)), mode)
            assertEquals(earlier, tokens.getAccount(twitch), mode)
            assertTrue(tokens.pendingRemovalsOf(twitch).isEmpty(), mode)

            val other = ProviderAccount(youtube, "y1", "yr1", 1L)
            assertTrue(tokens.saveNewSignIn(other), mode)
            val restarted = tokenManager(disk.restarted())
            assertEquals(earlier, restarted.getAccount(twitch), mode)
            assertTrue(restarted.pendingRemovalsOf(twitch).isEmpty(), mode)
            assertEquals(other, restarted.getAccount(youtube), mode)
        }
    }

    /**
     * Review threads 5078426431 and 5078426444: when a write fails and writing the previous state
     * back throws, either state may reach disk. The state that is safe either way is published
     * and written with the next commit: no account unless both agree, and every sign-in of either
     * kept as a pending removal, so nothing unrevoked is dropped and nothing uncertain is used.
     */
    @Test
    fun failedWriteWhoseRestoreThrows_publishesTheStateSafeEitherWay() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val earlier = ProviderAccount(provider, "a1", "r1", 1L)
            assertTrue(tokens.saveNewSignIn(earlier))

            disk.commitsToFail = 1
            disk.beforeCommit = { disk.beforeCommit = null; disk.writesToThrow = 1 }
            val signIn = ProviderAccount(provider, "a2", "r2", 1L)
            assertFalse(tokens.saveNewSignIn(signIn))

            val expected = setOf(PendingRemoval(earlier.signInId, earlier), PendingRemoval(signIn.signInId, signIn))
            assertNull(tokens.getAccount(provider))
            assertEquals(expected, tokens.pendingRemovalsOf(provider).toSet())
            assertTrue(tokens.hasUncertainState)

            val other = StreamingProvider.entries.first { it != provider }
            assertTrue(tokens.saveNewSignIn(ProviderAccount(other, "o", "or", 1L)))
            assertFalse(tokens.hasUncertainState)
            val restartedDisk = disk.restarted()
            val restarted = tokenManager(restartedDisk)
            assertNull(restarted.getAccount(provider))
            assertEquals(expected, restarted.pendingRemovalsOf(provider).toSet())

            assertTrue(restarted.removeIfSameSignIn(provider, signIn.signInId))
            assertTrue(restarted.removeIfSameSignIn(provider, earlier.signInId))
            assertTrue(tokenManager(restartedDisk.restarted()).pendingRemovalsOf(provider).isEmpty())
        }
    }

    /**
     * A new sign-in replaces the account in one commit; the earlier account, which nobody revoked,
     * stays a pending removal holding its tokens until it is disconnected, and its switch no
     * longer applies.
     */
    @Test
    fun replacement_keepsTheEarlierAccountAsAPendingRemoval() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(twitch, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(earlier))
        tokens.destinationSwitches().setEnabled(twitch, earlier.signInId, false)

        val next = ProviderAccount(twitch, "a2", "r2", 1L)
        assertTrue(tokens.saveNewSignIn(next))

        assertEquals(next, tokens.getAccount(twitch))
        assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), tokens.pendingRemovalsOf(twitch))
        assertTrue(tokens.destinationSwitches().loadEnabled().isEmpty())
        val restarted = tokenManager(disk.restarted())
        assertEquals(next, restarted.getAccount(twitch))
        assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), restarted.pendingRemovalsOf(twitch))
    }

    /** A sign-in superseded before its commit is never stored. */
    @Test
    fun supersededSignIn_isNeverStored() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(youtube, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(earlier))

        assertFalse(tokens.saveNewSignIn(ProviderAccount(youtube, "a2", "r2", 1L)) { false })

        assertEquals(earlier, tokens.getAccount(youtube))
        assertTrue(tokens.pendingRemovalsOf(youtube).isEmpty())
        assertEquals(earlier, tokenManager(disk.restarted()).getAccount(youtube))
    }

    /** Review architecture finding: a late refresh must not overwrite a newer sign-in. */
    @Test
    fun lateRefreshOfReplacedSignIn_isRejected() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val old = ProviderAccount(twitch, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(old))
        val newer = ProviderAccount(twitch, "a2", "r2", 1L)
        assertTrue(tokens.saveNewSignIn(newer))

        assertFalse(tokens.replaceIfSameSignIn(old.copy(accessToken = "a1-refreshed", refreshToken = "r1-rotated")))
        assertEquals(newer, tokens.getAccount(twitch))
        assertEquals(old, tokens.tokensToRevoke(twitch, old.signInId))

        val refreshed = newer.copy(accessToken = "a2-refreshed", refreshToken = "r2-rotated", expiresAtMs = 2L)
        assertTrue(tokens.replaceIfSameSignIn(refreshed))
        assertEquals(refreshed, tokenManager(disk.restarted()).getAccount(twitch))
    }

    @Test
    fun removal_isDurableAndKeepsANewerSignIn() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val old = ProviderAccount(youtube, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(old))
        val newer = ProviderAccount(youtube, "a2", "r2", 1L)
        assertTrue(tokens.saveNewSignIn(newer))

        assertTrue(tokens.removeIfSameSignIn(youtube, old.signInId))
        assertEquals(newer, tokens.getAccount(youtube))
        assertTrue(tokens.removeIfSameSignIn(youtube, newer.signInId))
        assertNull(tokens.getAccount(youtube))
        assertTrue(tokenManager(disk.restarted()).stateOf(youtube).signIns.isEmpty())
        // Nothing of an unknown sign-in is stored once no account is.
        assertTrue(tokens.removeIfSameSignIn(youtube, "unknown"))
    }

    /** A removal is reported only once it is on disk, so the caller keeps the saved switch otherwise. */
    @Test
    fun removalThatCannotBeCommitted_isNotReportedAsDone() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val account = ProviderAccount(youtube, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(account))
        tokens.destinationSwitches().setEnabled(youtube, account.signInId, false)

        disk.commitsToFail = 2
        assertFalse(tokens.removeIfSameSignIn(youtube, account.signInId))
        assertEquals(account, tokens.getAccount(youtube))
        assertEquals(account, tokenManager(disk.restarted()).getAccount(youtube))
        assertEquals(ProviderChoice(account.signInId, false), tokens.destinationSwitches().loadEnabled()[youtube])

        assertTrue(tokens.removeIfSameSignIn(youtube, account.signInId))
        assertNull(tokens.getAccount(youtube))
        assertTrue(tokens.destinationSwitches().loadEnabled().isEmpty())
        assertNull(tokenManager(disk.restarted()).getAccount(youtube))
    }

    /**
     * Review thread 5078426431: finishing an earlier sign-in's removal changes only that sign-in.
     * When its write fails, also twice, the account stays the account in this process and after
     * a restart, and the earlier sign-in stays retryable. It never removes the account itself.
     */
    @Test
    fun earlierSignInRemoval_neverTouchesTheAccount() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val earlier = ProviderAccount(provider, "a1", "r1", 1L)
            assertTrue(tokens.saveNewSignIn(earlier))
            val account = ProviderAccount(provider, "a2", "r2", 1L)
            assertTrue(tokens.saveNewSignIn(account))

            disk.commitsToFail = 2
            assertFalse(tokens.forgetRevokedPending(provider, earlier.signInId))
            assertEquals(account, tokens.getAccount(provider))
            assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), tokens.pendingRemovalsOf(provider))
            val restarted = tokenManager(disk.restarted())
            assertEquals(account, restarted.getAccount(provider))
            assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), restarted.pendingRemovalsOf(provider))

            assertFalse(tokens.forgetRevokedPending(provider, account.signInId))
            assertNull(tokens.pendingTokensToRevoke(provider, account.signInId))
            assertTrue(tokens.forgetRevokedPending(provider, earlier.signInId))
            assertEquals(account, tokens.getAccount(provider))
            val clean = tokenManager(disk.restarted())
            assertEquals(account, clean.getAccount(provider))
            assertTrue(clean.pendingRemovalsOf(provider).isEmpty())
        }
    }

    /**
     * Review thread 5078426454: a stored state that cannot be read is kept as it is, its provider
     * lists an unreadable unfinished removal, and nothing overwrites it; once it can be read
     * again, everything in it is back.
     */
    @Test
    fun unreadableState_isKeptListedAndNeverOverwritten() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val earlier = ProviderAccount(provider, "a1", "r1", 1L)
            val account = ProviderAccount(provider, "a2", "r2", 1L)
            tokenManager(disk).let {
                assertTrue(it.saveNewSignIn(earlier))
                assertTrue(it.saveNewSignIn(account))
            }
            val restartedDisk = disk.restarted().also { it.unreadable += "provider_state_${provider.name}" }
            val tokens = tokenManager(restartedDisk)

            assertFalse(tokens.accountsLoadedSuccessfully)
            assertNull(tokens.getAccount(provider))
            assertEquals(
                listOf(PendingRemoval(TokenManager.UNREADABLE_SIGN_IN_ID, null, unreadable = true)),
                tokens.pendingRemovalsOf(provider),
            )
            assertFalse(tokens.saveNewSignIn(ProviderAccount(provider, "a3", "r3", 1L)))
            assertFalse(tokens.removeIfSameSignIn(provider, TokenManager.UNREADABLE_SIGN_IN_ID))
            assertFailsWith<IOException> { tokens.destinationSwitches().loadEnabled() }
            assertFalse(tokens.readPendingAgain(provider, TokenManager.UNREADABLE_SIGN_IN_ID))
            val other = StreamingProvider.entries.first { it != provider }
            assertTrue(tokens.saveNewSignIn(ProviderAccount(other, "o", "or", 1L)))

            assertEquals(account, tokenManager(restartedDisk.restarted()).getAccount(provider))
            restartedDisk.unreadable.clear()
            assertTrue(tokens.readPendingAgain(provider, TokenManager.UNREADABLE_SIGN_IN_ID))
            assertEquals(account, tokens.getAccount(provider))
            assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), tokens.pendingRemovalsOf(provider))
        }
    }

    /**
     * Review thread 5074887500: renewed tokens are stored before they are revoked; when they
     * cannot be stored, they are reported as not kept, so they are never revoked, and the stored
     * tokens are as they were.
     */
    @Test
    fun renewedTokens_areStoredBeforeRevocationOrReportedNotKept() = runTest {
        for (replaced in listOf(false, true)) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val stored = ProviderAccount(twitch, "a1", "r1", 1L)
            assertTrue(tokens.saveNewSignIn(stored))
            if (replaced) assertTrue(tokens.saveNewSignIn(ProviderAccount(twitch, "b1", "s1", 1L)))
            val rotated = stored.copy(accessToken = "a1-new", refreshToken = "r1-new", expiresAtMs = 2L)

            disk.commitsToFail = 1
            assertFalse(tokens.retainRotatedTokens(rotated))
            assertEquals(stored, tokens.tokensToRevoke(twitch, stored.signInId))

            assertTrue(tokens.retainRotatedTokens(rotated))
            assertEquals(rotated, tokens.tokensToRevoke(twitch, stored.signInId))
            assertEquals(rotated, tokenManager(disk.restarted()).tokensToRevoke(twitch, stored.signInId))
            assertEquals(replaced, tokens.getAccount(twitch) != rotated)
        }
    }

    /**
     * Review threads 5074887500 and 5073734133: before a revocation exchanges a refresh token,
     * that is stored with the sign-in. Until renewed tokens of it are stored, also after a failed
     * save of them and a restart, a rejected refresh token does not count as revoked; the mark
     * goes once renewed tokens are stored or the user was told.
     */
    @Test
    fun renewalMark_survivesRestartUntilRenewedTokensAreStored() = runTest {
        for (replaced in listOf(false, true)) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val stored = ProviderAccount(twitch, "a1", "r1", 1L)
            assertTrue(tokens.saveNewSignIn(stored))
            if (replaced) assertTrue(tokens.saveNewSignIn(ProviderAccount(twitch, "b1", "s1", 1L)))
            assertFalse(tokens.renewalUnconfirmed(twitch, stored.signInId))

            assertTrue(tokens.beginRenewal(stored))
            assertTrue(tokens.renewalUnconfirmed(twitch, stored.signInId))
            disk.commitsToFail = 1
            assertFalse(tokens.keepRotatedTokens(stored.copy(accessToken = "a1-new", refreshToken = "r1-new")))

            val crashed = tokenManager(disk.restarted())
            assertEquals(stored, crashed.tokensToRevoke(twitch, stored.signInId))
            assertTrue(crashed.renewalUnconfirmed(twitch, stored.signInId))
            assertTrue(crashed.forgetLostRenewal(twitch, stored.signInId))
            assertFalse(crashed.renewalUnconfirmed(twitch, stored.signInId))

            val renewed = stored.copy(accessToken = "a1-next", refreshToken = "r1-next")
            assertTrue(tokens.keepRotatedTokens(renewed))
            assertFalse(tokens.renewalUnconfirmed(twitch, stored.signInId))
            assertFalse(tokenManager(disk.restarted()).renewalUnconfirmed(twitch, stored.signInId))
        }
    }

    /** A new sign-in's switch starts on; a switch applies only to its sign-in and goes with it. */
    @Test
    fun switch_appliesOnlyToItsSignInAndGoesWithIt() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val switches = tokens.destinationSwitches()
        val account = ProviderAccount(youtube, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(account))

        switches.setEnabled(youtube, account.signInId, false)
        assertEquals(mapOf(youtube to ProviderChoice(account.signInId, false)), switches.loadEnabled())
        assertFailsWith<IOException> { switches.setEnabled(youtube, "another", true) }
        assertEquals(ProviderChoice(account.signInId, false), tokenManager(disk.restarted()).destinationSwitches().loadEnabled()[youtube])

        disk.commitsToFail = 1
        assertFailsWith<IOException> { switches.setEnabled(youtube, account.signInId, true) }
        assertEquals(ProviderChoice(account.signInId, false), switches.loadEnabled()[youtube])

        assertTrue(tokens.removeIfSameSignIn(youtube, account.signInId))
        assertTrue(switches.loadEnabled().isEmpty())
        switches.clearEnabled(youtube)
        assertTrue(tokenManager(disk.restarted()).destinationSwitches().loadEnabled().isEmpty())
    }

    /**
     * Earlier versions stored the account and each unfinished sign-in in separate values. They are
     * converted into one state, as the account and pending removals, and removed with the next
     * commit; an account without a sign-in ID gets the legacy one.
     */
    @Test
    fun legacyValues_migrateIntoOneState() = runTest {
        val disk = FakeTokenStorage()
        disk.writeAll(
            mapOf(
                "TWITCH_access_token" to "a1",
                "TWITCH_refresh_token" to "r1",
                "TWITCH_expires_at" to "5",
                "TWITCH_user_name" to "User",
                "TWITCH_channel_id" to "C1",
                "pending_p1_TWITCH_access_token" to "p-access",
                "pending_p1_TWITCH_refresh_token" to "p-refresh",
                "pending_TWITCH_sign_in_ids" to "p1",
                "YOUTUBE_access_token" to "y1",
                "YOUTUBE_sign_in_id" to "s-yt",
            ),
        )
        val tokens = tokenManager(disk.restarted())

        val account = ProviderAccount(twitch, "a1", "r1", 5L, "User", "C1", signInId = "legacy")
        val pending = ProviderAccount(twitch, "p-access", "p-refresh", 0L, signInId = "p1")
        assertEquals(account, tokens.getAccount(twitch))
        assertEquals(listOf(PendingRemoval("p1", pending)), tokens.pendingRemovalsOf(twitch))
        assertEquals("s-yt", tokens.getAccount(youtube)?.signInId)

        val migrated = disk.restarted()
        val written = tokenManager(migrated)
        assertTrue(written.saveNewSignIn(ProviderAccount(twitch, "a2", "r2", 1L)))
        assertTrue(written.replaceIfSameSignIn(written.getAccount(youtube)!!.copy(accessToken = "y2")))
        assertEquals(setOf("provider_state_TWITCH", "provider_state_YOUTUBE"), migrated.restarted().keys())
        val after = tokenManager(migrated.restarted())
        assertEquals(listOf("p1", "legacy"), after.pendingRemovalsOf(twitch).map { it.signInId })
    }

    /**
     * Review architecture finding (b762838, minor): an account an older build stored after
     * running in place of this one is taken as a new sign-in, so the switch saved for the
     * account this build stored never applies to it, and that account stays revocable.
     */
    @Test
    fun accountAnOlderBuildStored_isANewSignIn() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val stored = ProviderAccount(youtube, "a1", "r1", 1L, "Channel", "UC1")
        assertTrue(tokens.saveNewSignIn(stored))
        tokens.destinationSwitches().setEnabled(youtube, stored.signInId, false)

        val olderBuild = disk.restarted()
        olderBuild.writeAll(mapOf("YOUTUBE_access_token" to "other-access", "YOUTUBE_channel_id" to "UC2"))

        val upgraded = tokenManager(olderBuild.restarted())
        val account = upgraded.getAccount(youtube)
        assertEquals("other-access", account?.accessToken)
        assertNotEquals(stored.signInId, account?.signInId)
        assertTrue(upgraded.destinationSwitches().loadEnabled().isEmpty())
        assertEquals(listOf(PendingRemoval(stored.signInId, stored)), upgraded.pendingRemovalsOf(youtube))
    }

    private fun TestScope.tokenManager(disk: FakeTokenStorage) =
        TokenManager(disk, StandardTestDispatcher(testScheduler), SilentTokenLog)
}
