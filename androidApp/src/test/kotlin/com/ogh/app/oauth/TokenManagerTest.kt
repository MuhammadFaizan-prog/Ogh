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
        assertEquals(account, tokenManager(disk).getAccount(StreamingProvider.YOUTUBE))
    }

    @Test
    fun failedCommitOrEncryption_leavesTheStoredRecordAndAccountUnchanged() = runTest {
        val disk = FakeTokenStorage()
        val tokens = tokenManager(disk)
        val earlier = ProviderAccount(StreamingProvider.TWITCH, "a1", "r1", 1L)
        assertTrue(tokens.saveNewSignIn(earlier))

        disk.failCommits = true
        assertFalse(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.TWITCH, "a2", "r2", 1L)))
        disk.failCommits = false
        disk.failEncryption = true
        assertFalse(tokens.saveNewSignIn(ProviderAccount(StreamingProvider.TWITCH, "a3", "r3", 1L)))

        assertEquals(earlier, tokens.getAccount(StreamingProvider.TWITCH))
        disk.failEncryption = false
        assertEquals(earlier, tokenManager(disk).getAccount(StreamingProvider.TWITCH))
    }

    @Test
    fun accountWithoutSignInId_loadsWithTheLegacyId() = runTest {
        val disk = FakeTokenStorage()
        disk.writeAll(mapOf("YOUTUBE_access_token" to "access", "YOUTUBE_refresh_token" to "refresh"))

        assertEquals("legacy", tokenManager(disk).getAccount(StreamingProvider.YOUTUBE)?.signInId)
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
        assertEquals(newer, tokenManager(disk).getAccount(StreamingProvider.TWITCH))

        // A refresh of the stored sign-in, including a rotated refresh token, is saved.
        val refreshed = newer.copy(accessToken = "a2-refreshed", refreshToken = "r2-rotated", expiresAtMs = 2L)
        assertTrue(tokens.replaceIfSameSignIn(refreshed))
        assertEquals(refreshed, tokenManager(disk).getAccount(StreamingProvider.TWITCH))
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

        disk.failCommits = true
        assertFalse(tokens.removeIfSameSignIn(StreamingProvider.YOUTUBE, newer.signInId))
        assertEquals(newer, tokens.getAccount(StreamingProvider.YOUTUBE))
        disk.failCommits = false
        assertTrue(tokens.removeIfSameSignIn(StreamingProvider.YOUTUBE, newer.signInId))
        assertNull(tokens.getAccount(StreamingProvider.YOUTUBE))
        assertNull(tokenManager(disk).getAccount(StreamingProvider.YOUTUBE))
    }

    private fun TestScope.tokenManager(disk: FakeTokenStorage) =
        TokenManager(disk, StandardTestDispatcher(testScheduler), SilentLog)

    /** Holds only what a commit put on disk; a new [TokenManager] over it is a restarted process. */
    private class FakeTokenStorage : TokenStorage {
        private val disk = mutableMapOf<String, String>()
        var failCommits = false
        var failEncryption = false

        override fun writeAll(values: Map<String, String?>): Boolean {
            if (failEncryption) throw IllegalStateException("Test encryption error")
            if (failCommits) return false
            for ((name, value) in values) {
                if (value == null) disk.remove(name) else disk[name] = value
            }
            return true
        }

        override fun read(name: String): String? = disk[name]

        override fun removeAll(names: List<String>): Boolean {
            if (failCommits) return false
            names.forEach(disk::remove)
            return true
        }
    }

    private object SilentLog : TokenLog {
        override fun info(message: String) = Unit
        override fun error(message: String, error: Throwable) = Unit
    }
}
