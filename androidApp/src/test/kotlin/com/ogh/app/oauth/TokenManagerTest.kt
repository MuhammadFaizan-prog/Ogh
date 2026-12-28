package com.ogh.app.oauth

import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TokenManagerTest {

    /** Review thread 5069106984: the whole record, sign-in ID included, is on disk once saved. */
    @Test
    fun savedSignIn_isDurableAndSurvivesRestart() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val account = ProviderAccount(StreamingProvider.YOUTUBE, "access", "refresh", 1L, "Channel", "UC1")

        assertTrue(tokens.saveNewSignIn(account))

        assertEquals(account, tokens.getAccount(StreamingProvider.YOUTUBE))
        assertEquals(account, tokenManager(disk.restarted()).getAccount(StreamingProvider.YOUTUBE))
    }

    @Test
    fun failedEncryption_leavesTheStoredRecordAndAccountUnchanged() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(StreamingProvider.TWITCH, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(earlier))

        disk.failEncryption = true
        assertFalse(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.TWITCH, "a3", "r3", 1L)))

        assertEquals(earlier, tokens.getAccount(StreamingProvider.TWITCH))
        disk.failEncryption = false
        assertEquals(earlier, tokenManager(disk.restarted()).getAccount(StreamingProvider.TWITCH))
    }

    /**
     * Review thread 5069106984: Android applies a failed commit in memory and the next commit
     * writes it. A failed replacement sign-in must not reach disk with a later write for another
     * provider, where its ID would not match the earlier account's Off switch after a restart.
     */
    @Test
    fun failedCommit_isRolledBackSoALaterWriteCannotPersistIt() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(StreamingProvider.TWITCH, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(earlier))

        disk.commitsToFail = 1
        assertFalse(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.TWITCH, "a2", null, 1L, "New")))
        assertEquals(earlier, tokens.getAccount(StreamingProvider.TWITCH))

        val youtube = ProviderAccount(StreamingProvider.YOUTUBE, "y1", "yr1", 1L, "Channel", "UC1")
        assertTrue(tokens.saveNewSignIn(youtube))

        val restarted = tokenManager(disk.restarted())
        assertEquals(earlier, restarted.getAccount(StreamingProvider.TWITCH))
        assertEquals(youtube, restarted.getAccount(StreamingProvider.YOUTUBE))
    }

    @Test
    fun failedFirstSignIn_isRolledBackSoALaterWriteCannotPersistIt() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)

        disk.commitsToFail = 1
        assertFalse(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.TWITCH, "a1", "r1", 1L)))
        assertTrue(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.YOUTUBE, "y1", "yr1", 1L)))

        assertNull(tokens.getAccount(StreamingProvider.TWITCH))
        assertNull(tokenManager(disk.restarted()).getAccount(StreamingProvider.TWITCH))
    }

    /**
     * When the rollback cannot be committed either, the failed sign-in may still reach disk, so
     * the record is dropped: a restart then finds no account instead of one that would start on.
     */
    @Test
    fun failedRollback_dropsTheRecordInsteadOfLeavingAnUncertainOne() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(StreamingProvider.TWITCH, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(earlier))

        disk.commitsToFail = 2
        assertFalse(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.TWITCH, "a2", "r2", 1L)))
        assertNull(tokens.getAccount(StreamingProvider.TWITCH))
        assertTrue(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.YOUTUBE, "y1", "yr1", 1L)))

        assertNull(tokenManager(disk.restarted()).getAccount(StreamingProvider.TWITCH))
        assertTrue(disk.restarted().keys().none { it.startsWith("TWITCH_") })
    }

    @Test
    fun accountWithoutSignInId_loadsWithTheLegacyId() = runTest {
        val disk = FakeTokenStorage()
        disk.writeAll(mapOf("YOUTUBE_access_token" to "access", "YOUTUBE_refresh_token" to "refresh"))

        assertEquals("legacy", tokenManager(disk.restarted()).getAccount(StreamingProvider.YOUTUBE)?.signInId)
    }

    /** Review architecture finding: a late refresh must not overwrite a newer sign-in. */
    @Test
    fun lateRefreshOfReplacedSignIn_isRejected() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val old = ProviderAccount(StreamingProvider.TWITCH, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(old))
        val newer = ProviderAccount(StreamingProvider.TWITCH, "a2", "r2", 1L)
        assertTrue(tokens.saveNewSignIn(newer))

        assertFalse(tokens.replaceIfSameSignIn(old.copy(accessToken = "a1-refreshed", refreshToken = "r1-rotated")))
        assertEquals(newer, tokens.getAccount(StreamingProvider.TWITCH))
        assertEquals(newer, tokenManager(disk.restarted()).getAccount(StreamingProvider.TWITCH))

        // A refresh of the stored sign-in, including a rotated refresh token, is saved.
        val refreshed = newer.copy(accessToken = "a2-refreshed", refreshToken = "r2-rotated", expiresAtMs = 2L)
        assertTrue(tokens.replaceIfSameSignIn(refreshed))
        assertEquals(refreshed, tokenManager(disk.restarted()).getAccount(StreamingProvider.TWITCH))
    }

    @Test
    fun removal_isDurableAndKeepsANewerSignIn() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val old = ProviderAccount(StreamingProvider.YOUTUBE, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(old))
        val newer = ProviderAccount(StreamingProvider.YOUTUBE, "a2", "r2", 1L)
        assertTrue(tokens.saveNewSignIn(newer))

        assertFalse(tokens.removeIfSameSignIn(StreamingProvider.YOUTUBE, old.signInId))
        assertEquals(newer, tokens.getAccount(StreamingProvider.YOUTUBE))

        disk.commitsToFail = 1
        assertFalse(tokens.removeIfSameSignIn(StreamingProvider.YOUTUBE, newer.signInId))
        assertEquals(newer, tokens.getAccount(StreamingProvider.YOUTUBE))
        assertTrue(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.TWITCH, "t1", "tr1", 1L)))
        assertEquals(newer, tokenManager(disk.restarted()).getAccount(StreamingProvider.YOUTUBE))
        assertTrue(tokens.removeIfSameSignIn(StreamingProvider.YOUTUBE, newer.signInId))
        assertNull(tokens.getAccount(StreamingProvider.YOUTUBE))
        assertNull(tokenManager(disk.restarted()).getAccount(StreamingProvider.YOUTUBE))
    }

    /** A removal is reported only once it is on disk, so the caller keeps the saved switch otherwise. */
    @Test
    fun removalThatCannotBeCommitted_isNotReportedAsDone() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val account = ProviderAccount(StreamingProvider.YOUTUBE, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(account))

        disk.commitsToFail = 3
        assertFalse(tokens.removeIfSameSignIn(StreamingProvider.YOUTUBE, account.signInId))
        assertEquals(account, tokenManager(disk.restarted()).getAccount(StreamingProvider.YOUTUBE))

        // Not a usable account, but still a pending removal that can be retried in this process.
        assertNull(tokens.getAccount(StreamingProvider.YOUTUBE))
        assertEquals(PendingRemoval(account.signInId, null), tokens.pendingRemoval(StreamingProvider.YOUTUBE))
        assertTrue(tokens.removeIfSameSignIn(StreamingProvider.YOUTUBE, account.signInId))
        assertNull(tokens.pendingRemoval(StreamingProvider.YOUTUBE))
        assertNull(tokenManager(disk.restarted()).getAccount(StreamingProvider.YOUTUBE))
    }

    /**
     * Review architecture finding (77417cb): a replacement whose save and recovery fail drops the
     * earlier account from memory. Nobody revoked it, so its removal stays pending with its tokens
     * until it is disconnected, even once a commit confirms the removal on disk.
     */
    @Test
    fun failedReplacement_keepsTheEarlierSignInsTokensUntilItIsDisconnected() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(StreamingProvider.YOUTUBE, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(earlier))

        disk.commitsToFail = 3
        assertFalse(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.YOUTUBE, "a2", "r2", 1L)))
        assertNull(tokens.getAccount(StreamingProvider.YOUTUBE))
        assertEquals(PendingRemoval(earlier.signInId, earlier), tokens.pendingRemoval(StreamingProvider.YOUTUBE))

        // An unrelated commit confirms the removal on disk but keeps the tokens to revoke.
        assertTrue(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.TWITCH, "t", "tr", 1L)))
        assertNull(tokenManager(disk.restarted()).getAccount(StreamingProvider.YOUTUBE))
        assertEquals(PendingRemoval(earlier.signInId, earlier), tokens.pendingRemoval(StreamingProvider.YOUTUBE))

        disk.commitsToFail = 1
        assertFalse(tokens.removeIfSameSignIn(StreamingProvider.YOUTUBE, earlier.signInId))
        assertEquals(earlier, tokens.pendingRemoval(StreamingProvider.YOUTUBE)?.accountToRevoke)
        assertTrue(tokens.removeIfSameSignIn(StreamingProvider.YOUTUBE, earlier.signInId))
        assertNull(tokens.pendingRemoval(StreamingProvider.YOUTUBE))
        assertNull(tokenManager(disk.restarted()).getAccount(StreamingProvider.YOUTUBE))
    }

    /** Known gap (a226ed8): a replacement whose rollback fails but whose drop commits lost the old tokens. */
    @Test
    fun droppedReplacement_keepsTheEarlierSignInsTokens() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(StreamingProvider.TWITCH, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(earlier))

        disk.commitsToFail = 2
        assertFalse(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.TWITCH, "a2", "r2", 1L)))

        assertNull(tokens.getAccount(StreamingProvider.TWITCH))
        assertNull(tokenManager(disk.restarted()).getAccount(StreamingProvider.TWITCH))
        assertEquals(PendingRemoval(earlier.signInId, earlier), tokens.pendingRemoval(StreamingProvider.TWITCH))

        // A new sign-in of the provider becomes the account; the earlier sign-in's tokens, which
        // nobody revoked, stay a pending removal of their own until it is disconnected.
        val next = ProviderAccount(StreamingProvider.TWITCH, "a3", "r3", 1L)
        assertTrue(tokens.saveNewSignIn(next))
        assertEquals(next, tokens.getAccount(StreamingProvider.TWITCH))
        assertEquals(listOf(PendingRemoval(earlier.signInId, earlier)), tokens.pendingRemovalsOf(StreamingProvider.TWITCH))
        assertTrue(tokens.removeIfSameSignIn(StreamingProvider.TWITCH, earlier.signInId))
        assertTrue(tokens.pendingRemovalsOf(StreamingProvider.TWITCH).isEmpty())
        assertEquals(next, tokenManager(disk.restarted()).getAccount(StreamingProvider.TWITCH))
    }

    /**
     * Review thread 5073734133: tokens rotated while revoking a pending removal, which is no
     * usable account, replace the tokens it holds for the retry and reach disk as its pending
     * record, which a restart loads as the same pending removal and never as an account.
     */
    @Test
    fun rotatedTokensOfAPendingRemoval_areKeptForItsRetry() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(StreamingProvider.TWITCH, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(earlier))
        disk.commitsToFail = 2
        assertFalse(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.TWITCH, "a2", "r2", 1L)))
        assertEquals(PendingRemoval(earlier.signInId, earlier), tokens.pendingRemoval(StreamingProvider.TWITCH))

        val rotated = earlier.copy(accessToken = "a1-new", refreshToken = "r1-new")
        assertTrue(tokens.keepRotatedTokens(rotated))

        assertNull(tokens.getAccount(StreamingProvider.TWITCH))
        assertEquals(PendingRemoval(earlier.signInId, rotated), tokens.pendingRemoval(StreamingProvider.TWITCH))
        val restartedDisk = disk.restarted()
        val restarted = tokenManager(restartedDisk)
        assertNull(restarted.getAccount(StreamingProvider.TWITCH))
        assertEquals(PendingRemoval(earlier.signInId, rotated), restarted.pendingRemoval(StreamingProvider.TWITCH))

        assertTrue(restarted.removeIfSameSignIn(StreamingProvider.TWITCH, earlier.signInId))
        assertNull(restarted.pendingRemoval(StreamingProvider.TWITCH))
        assertTrue(restartedDisk.restarted().keys().isEmpty())
    }

    /**
     * Review thread 5073734128: a sign-in superseded while it is written never becomes the
     * account on disk. A thrown encryption error while its pending copy is removed leaves that
     * copy in storage; it stays a pending removal with its tokens and a restart never loads it
     * as the account, even after later commits write it out.
     */
    @Test
    fun supersededSignInWhoseCleanupThrows_isNeverLoadedAsTheAccount() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val earlier = ProviderAccount(provider, "a1", "r1", 1L)
            assertTrue(tokens.saveNewSignIn(earlier))
            var current = true
            disk.beforeCommit = {
                disk.beforeCommit = null
                current = false
                disk.failEncryption = true
            }
            val superseded = ProviderAccount(provider, "a2", "r2", 1L)

            assertFalse(tokens.saveNewSignIn(superseded) { current })
            disk.failEncryption = false

            assertEquals(earlier, tokens.getAccount(provider))
            assertEquals(PendingRemoval(superseded.signInId, superseded), tokens.pendingRemoval(provider))
            val other = StreamingProvider.entries.first { it != provider }
            assertTrue(tokens.saveNewSignIn(ProviderAccount(other, "o", "or", 1L)))
            val restarted = tokenManager(disk.restarted())
            assertEquals(earlier, restarted.getAccount(provider))
            assertEquals(PendingRemoval(superseded.signInId, superseded), restarted.pendingRemoval(provider))
        }
    }

    /**
     * Review thread 5074887463: when the commit that accepts a new sign-in throws, the sign-in
     * stays a pending removal holding its tokens, beside one left earlier by a superseded
     * sign-in, in this process and after a restart. Neither is ever loaded as the account, and
     * each can be disconnected without touching the stored account.
     */
    @Test
    fun throwingAcceptance_keepsTheSignInPendingBesideAnEarlierLeftover() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val tokens = tokenManager(disk)
            val earlier = ProviderAccount(provider, "a1", "r1", 1L)
            assertTrue(tokens.saveNewSignIn(earlier))
            val leftover = leaveSupersededSignIn(disk, tokens, provider)

            // The pending record is written; encrypting the acceptance then throws.
            disk.beforeCommit = {
                disk.beforeCommit = null
                disk.failEncryption = true
            }
            val signIn = ProviderAccount(provider, "a3", "r3", 1L)
            assertFalse(tokens.saveNewSignIn(signIn))
            disk.failEncryption = false

            val expected = listOf(PendingRemoval(leftover.signInId, leftover), PendingRemoval(signIn.signInId, signIn))
            assertEquals(earlier, tokens.getAccount(provider))
            assertEquals(expected, tokens.pendingRemovalsOf(provider))
            val other = StreamingProvider.entries.first { it != provider }
            assertTrue(tokens.saveNewSignIn(ProviderAccount(other, "o", "or", 1L)))
            val restartedDisk = disk.restarted()
            val restarted = tokenManager(restartedDisk)
            assertEquals(earlier, restarted.getAccount(provider))
            assertEquals(expected, restarted.pendingRemovalsOf(provider))

            assertTrue(restarted.removeIfSameSignIn(provider, signIn.signInId))
            assertTrue(restarted.removeIfSameSignIn(provider, leftover.signInId))
            assertEquals(earlier, restarted.getAccount(provider))
            assertTrue(restarted.pendingRemovalsOf(provider).isEmpty())
            val clean = tokenManager(restartedDisk.restarted())
            assertEquals(earlier, clean.getAccount(provider))
            assertTrue(clean.pendingRemovalsOf(provider).isEmpty())
        }
    }

    /**
     * Review thread 5074887474: after a restart, a stored account and a leftover sign-in awaiting
     * revocation coexist. A refresh of the account whose commit fails is rolled back without
     * removing the leftover's record, so it is still pending after a second restart.
     */
    @Test
    fun failedRefreshRollback_keepsALeftoverSignInAcrossRestart() = runTest {
        val disk = FakeTokenStorage()
        val earlier = ProviderAccount(StreamingProvider.TWITCH, "a1", "r1", 1L)
        val leftover = tokenManager(disk).let { tokens ->
            assertTrue(tokens.saveNewSignIn(earlier))
            leaveSupersededSignIn(disk, tokens, StreamingProvider.TWITCH)
        }
        val restartedDisk = disk.restarted()
        val tokens = tokenManager(restartedDisk)
        assertEquals(listOf(PendingRemoval(leftover.signInId, leftover)), tokens.pendingRemovalsOf(StreamingProvider.TWITCH))

        restartedDisk.commitsToFail = 1
        assertFalse(tokens.replaceIfSameSignIn(earlier.copy(accessToken = "a1-new", refreshToken = "r1-new")))
        assertEquals(earlier, tokens.getAccount(StreamingProvider.TWITCH))
        // A later commit writes everything Android holds in memory.
        assertTrue(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.YOUTUBE, "y", "yr", 1L)))

        val again = tokenManager(restartedDisk.restarted())
        assertEquals(earlier, again.getAccount(StreamingProvider.TWITCH))
        assertEquals(listOf(PendingRemoval(leftover.signInId, leftover)), again.pendingRemovalsOf(StreamingProvider.TWITCH))
    }

    /**
     * Review architecture finding (f04c659, minor): a new sign-in never overwrites the pending
     * record of a leftover sign-in recovered after a restart, so its tokens can still be revoked.
     */
    @Test
    fun newSignIn_keepsARecoveredLeftoverSignIn() = runTest {
        for (provider in StreamingProvider.entries) {
            val disk = FakeTokenStorage()
            val earlier = ProviderAccount(provider, "a1", "r1", 1L)
            val leftover = tokenManager(disk).let { tokens ->
                assertTrue(tokens.saveNewSignIn(earlier))
                leaveSupersededSignIn(disk, tokens, provider)
            }
            val restartedDisk = disk.restarted()
            val tokens = tokenManager(restartedDisk)

            val next = ProviderAccount(provider, "a3", "r3", 1L)
            assertTrue(tokens.saveNewSignIn(next))

            assertEquals(next, tokens.getAccount(provider))
            assertEquals(listOf(PendingRemoval(leftover.signInId, leftover)), tokens.pendingRemovalsOf(provider))
            val again = tokenManager(restartedDisk.restarted())
            assertEquals(next, again.getAccount(provider))
            assertEquals(listOf(PendingRemoval(leftover.signInId, leftover)), again.pendingRemovalsOf(provider))
        }
    }

    /**
     * Review architecture finding (f04c659, major): tokens renewed while revoking a sign-in that
     * a new sign-in replaced meanwhile are kept as a pending removal of their own, on disk, and
     * never written over the replacement. Removing them leaves the replacement alone.
     */
    @Test
    fun rotatedTokensOfAReplacedSignIn_areKeptOnTheirOwn() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(StreamingProvider.TWITCH, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(earlier))
        val replacement = ProviderAccount(StreamingProvider.TWITCH, "a2", "r2", 1L)
        assertTrue(tokens.saveNewSignIn(replacement))

        val rotated = earlier.copy(accessToken = "a1-new", refreshToken = "r1-new")
        assertTrue(tokens.keepRotatedTokens(rotated))

        assertEquals(replacement, tokens.getAccount(StreamingProvider.TWITCH))
        assertEquals(rotated, tokens.tokensToRevoke(StreamingProvider.TWITCH, earlier.signInId))
        assertEquals(replacement, tokens.tokensToRevoke(StreamingProvider.TWITCH, replacement.signInId))
        val restartedDisk = disk.restarted()
        val restarted = tokenManager(restartedDisk)
        assertEquals(replacement, restarted.getAccount(StreamingProvider.TWITCH))
        assertEquals(listOf(PendingRemoval(earlier.signInId, rotated)), restarted.pendingRemovalsOf(StreamingProvider.TWITCH))

        assertTrue(restarted.removeIfSameSignIn(StreamingProvider.TWITCH, earlier.signInId))
        assertEquals(replacement, restarted.getAccount(StreamingProvider.TWITCH))
        assertTrue(restarted.pendingRemovalsOf(StreamingProvider.TWITCH).isEmpty())
        val clean = tokenManager(restartedDisk.restarted())
        assertEquals(replacement, clean.getAccount(StreamingProvider.TWITCH))
        assertTrue(clean.pendingRemovalsOf(StreamingProvider.TWITCH).isEmpty())
    }

    /**
     * Review thread 5074887500: when renewed tokens cannot be saved, they are still held in
     * memory as the tokens that revoke their sign-in, never the consumed ones, and the next
     * attempt writes them, so a restart keeps them too.
     */
    @Test
    fun rotatedTokensWhoseSaveFails_areHeldAndThenSaved() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val stored = ProviderAccount(StreamingProvider.TWITCH, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(stored))
        val rotated = stored.copy(accessToken = "a1-new", refreshToken = "r1-new", expiresAtMs = 2L)

        disk.commitsToFail = 1
        assertFalse(tokens.keepRotatedTokens(rotated))

        assertEquals(stored, tokens.getAccount(StreamingProvider.TWITCH))
        assertEquals(rotated, tokens.tokensToRevoke(StreamingProvider.TWITCH, stored.signInId))
        assertEquals(stored, tokenManager(disk.restarted()).getAccount(StreamingProvider.TWITCH))

        assertTrue(tokens.saveRetainedTokens(StreamingProvider.TWITCH, stored.signInId))

        assertEquals(rotated, tokens.getAccount(StreamingProvider.TWITCH))
        assertTrue(tokens.pendingRemovalsOf(StreamingProvider.TWITCH).isEmpty())
        val restarted = tokenManager(disk.restarted())
        assertEquals(rotated, restarted.getAccount(StreamingProvider.TWITCH))
        assertEquals(rotated, restarted.tokensToRevoke(StreamingProvider.TWITCH, stored.signInId))
    }

    /**
     * Leaves a sign-in of [provider] that was superseded while it was written and whose cleanup
     * threw: its pending record stays on disk beside the stored account. Returns that sign-in.
     */
    private suspend fun leaveSupersededSignIn(
        disk: FakeTokenStorage,
        tokens: TokenManager,
        provider: StreamingProvider,
    ): ProviderAccount {
        var current = true
        disk.beforeCommit = {
            disk.beforeCommit = null
            current = false
            disk.failEncryption = true
        }
        val superseded = ProviderAccount(provider, "a2", "r2", 1L)
        assertFalse(tokens.saveNewSignIn(superseded) { current })
        disk.failEncryption = false
        // Written out with the next commit, as any record Android holds in memory.
        val other = StreamingProvider.entries.first { it != provider }
        assertTrue(tokens.saveNewSignIn(ProviderAccount(other, "x", "xr", 1L)))
        return superseded
    }

    private fun TestScope.tokenManager(disk: FakeTokenStorage) =
        TokenManager(disk, StandardTestDispatcher(testScheduler), SilentTokenLog)

}
