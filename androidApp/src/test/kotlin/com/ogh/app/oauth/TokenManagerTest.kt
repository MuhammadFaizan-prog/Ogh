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
        assertEquals(account.signInId, tokens.pendingRemoval(StreamingProvider.YOUTUBE))
        assertTrue(tokens.removeIfSameSignIn(StreamingProvider.YOUTUBE, account.signInId))
        assertNull(tokens.pendingRemoval(StreamingProvider.YOUTUBE))
        assertNull(tokenManager(disk.restarted()).getAccount(StreamingProvider.YOUTUBE))
    }

    /**
     * Review architecture finding (77417cb): a replacement whose save and recovery fail drops the
     * earlier account from memory; its removal stays pending until confirmed on disk.
     */
    @Test
    fun failedReplacement_leavesTheEarlierSignInPendingRemoval() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(StreamingProvider.YOUTUBE, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(earlier))

        disk.commitsToFail = 3
        assertFalse(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.YOUTUBE, "a2", "r2", 1L)))
        assertNull(tokens.getAccount(StreamingProvider.YOUTUBE))
        assertEquals(earlier.signInId, tokens.pendingRemoval(StreamingProvider.YOUTUBE))

        disk.commitsToFail = 1
        assertFalse(tokens.removeIfSameSignIn(StreamingProvider.YOUTUBE, earlier.signInId))
        assertTrue(tokens.removeIfSameSignIn(StreamingProvider.YOUTUBE, earlier.signInId))
        assertNull(tokenManager(disk.restarted()).getAccount(StreamingProvider.YOUTUBE))
    }

    private fun TestScope.tokenManager(disk: FakeTokenStorage) =
        TokenManager(disk, StandardTestDispatcher(testScheduler), SilentLog)

    /**
     * Models Android's SharedPreferences: every edit is applied in memory first, even when its
     * commit then fails, and each successful commit writes the whole in-memory state to disk.
     * [restarted] is a new process reading only what reached disk.
     */
    private class FakeTokenStorage(onDisk: Map<String, String> = emptyMap()) : TokenStorage {
        private val disk = onDisk.toMutableMap()
        private val memory = onDisk.toMutableMap()
        var failEncryption = false
        /** How many of the next commits fail. */
        var commitsToFail = 0

        fun restarted() = FakeTokenStorage(disk)

        fun keys(): Set<String> = disk.keys

        override fun writeAll(values: Map<String, String?>): Boolean {
            if (failEncryption) throw IllegalStateException("Test encryption error")
            for ((name, value) in values) {
                if (value == null) memory.remove(name) else memory[name] = value
            }
            return commit()
        }

        override fun read(name: String): String? = memory[name]

        override fun removeAll(names: List<String>): Boolean {
            names.forEach(memory::remove)
            return commit()
        }

        private fun commit(): Boolean {
            if (commitsToFail > 0) {
                commitsToFail -= 1
                return false
            }
            disk.clear()
            disk.putAll(memory)
            return true
        }
    }

    private object SilentLog : TokenLog {
        override fun info(message: String) = Unit
        override fun error(message: String, error: Throwable) = Unit
    }
}
