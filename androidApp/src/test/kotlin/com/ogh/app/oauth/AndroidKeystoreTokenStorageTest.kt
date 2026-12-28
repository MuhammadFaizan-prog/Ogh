package com.ogh.app.oauth

import android.content.SharedPreferences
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

/**
 * The account store and the destination list share one preferences file, and Android writes the
 * whole in-memory file with every commit or apply, also one whose own commit failed before.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AndroidKeystoreTokenStorageTest {

    /**
     * Review comment 5079459939 (CodeRabbit, 5c8b834): a replacement sign-in whose commit fails,
     * and whose write-back throws, is never stored by a later write of the destination list, so
     * a restart still has the earlier account, its switch Off, and no trace of the replacement.
     */
    @Test
    fun failedCommit_isNeverStoredByAnotherWriterOfTheFile() = runTest {
        for (provider in StreamingProvider.entries) {
            val file = FakePreferences()
            val cipher = FakeCipher()
            val tokens = tokenManager(AndroidKeystoreTokenStorage(file, cipher))
            val earlier = ProviderAccount(provider, "a1", "r1", 1L, channelId = "c1")
            assertTrue(tokens.saveNewSignIn(earlier))
            tokens.destinationSwitches().setEnabled(provider, earlier.signInId, false)

            // The replacement's commit fails, then writing the earlier value back cannot encrypt.
            file.commitsToFail = 1
            file.onCommit = { cipher.failing = true }
            val replacement = ProviderAccount(provider, "a2", "r2", 1L, channelId = "c2")
            assertFalse(tokens.saveNewSignIn(replacement))
            cipher.failing = false
            file.onCommit = null

            // The destination list is written to the same file, as removing a row does.
            AndroidKeystoreTokenStorage(file, cipher).write("manual_destinations_v1", "[]")

            val restarted = tokenManager(AndroidKeystoreTokenStorage(file.restarted(), cipher))
            assertEquals(earlier, restarted.getAccount(provider), provider.name)
            assertEquals(false, restarted.stateOf(provider).accountSwitch?.enabled, provider.name)
            assertNull(restarted.tokensToRevoke(provider, replacement.signInId), provider.name)
        }
    }

    /** A failed commit, of a write or a removal, leaves the previous values in memory. */
    @Test
    fun failedCommit_leavesThePreviousValuesInMemory() {
        val file = FakePreferences()
        val storage = AndroidKeystoreTokenStorage(file, FakeCipher())
        assertTrue(storage.writeAll(mapOf("a" to "1", "b" to "2")))

        file.commitsToFail = 1
        assertFalse(storage.writeAll(mapOf("a" to "3", "b" to null, "c" to "4")))
        assertEquals("1", storage.read("a"))
        assertEquals("2", storage.read("b"))
        assertNull(storage.read("c"))

        file.commitsToFail = 1
        assertFalse(storage.removeAll(listOf("a")))
        assertEquals("1", storage.read("a"))

        storage.write("other", "x")
        val restarted = AndroidKeystoreTokenStorage(file.restarted(), FakeCipher())
        assertEquals("1", restarted.read("a"))
        assertEquals("2", restarted.read("b"))
        assertNull(restarted.read("c"))
    }

    private fun TestScope.tokenManager(storage: TokenStorage) =
        TokenManager(storage, StandardTestDispatcher(testScheduler), SilentTokenLog)

    private class FakeCipher : TokenCipher {
        var failing = false

        override fun encrypt(value: String): String {
            if (failing) throw IllegalStateException("Test encryption error")
            return "enc:$value"
        }

        override fun decrypt(encoded: String): String = encoded.removePrefix("enc:")
    }

    /**
     * SharedPreferences as Android implements it: an edit is applied in memory first, kept there
     * when its commit fails, and every commit or apply writes the whole memory to disk.
     */
    private class FakePreferences(onDisk: Map<String, String> = emptyMap()) : SharedPreferences {
        private val disk = onDisk.toMutableMap()
        private val memory = onDisk.toMutableMap()
        var commitsToFail = 0
        var onCommit: (() -> Unit)? = null

        fun restarted() = FakePreferences(disk)

        override fun getAll(): MutableMap<String, *> = memory.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = memory[key] ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = key in memory
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val changes = mutableMapOf<String, String?>()

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                changes[key] = value
                return this
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = this
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = this
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = this
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = this
            override fun remove(key: String): SharedPreferences.Editor {
                changes[key] = null
                return this
            }
            override fun clear(): SharedPreferences.Editor = this

            override fun commit(): Boolean {
                applyToMemory()
                onCommit?.invoke()
                if (commitsToFail > 0) {
                    commitsToFail -= 1
                    return false
                }
                disk.clear()
                disk.putAll(memory)
                return true
            }

            override fun apply() {
                applyToMemory()
                disk.clear()
                disk.putAll(memory)
            }

            private fun applyToMemory() {
                for ((key, value) in changes) {
                    if (value == null) memory.remove(key) else memory[key] = value
                }
            }
        }
    }
}
