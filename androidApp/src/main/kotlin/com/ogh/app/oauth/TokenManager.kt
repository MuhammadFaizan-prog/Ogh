package com.ogh.app.oauth

import android.content.Context
import android.util.Log
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Manages OAuth tokens for connected provider accounts.
 *
 * Tokens are encrypted with AES-GCM using a non-exportable Android Keystore key.
 * Storage initialization and decryption fail closed; tokens are never stored in plaintext.
 *
 * One instance serves the whole process ([get]). Each change writes the whole account record
 * in one commit off the main thread and is published only once it is on disk, so a destination
 * switch is never saved for a sign-in whose record could be lost.
 */
class TokenManager internal constructor(
    private val storage: TokenStorage?,
    private val ioDispatcher: CoroutineDispatcher,
    private val log: TokenLog,
) {

    companion object {
        private const val TAG = "TokenManager"
        private const val LEGACY_SIGN_IN_ID = "legacy"

        @Volatile
        private var instance: TokenManager? = null

        /** The process-wide token store, shared by every Activity and callback. */
        fun get(context: Context): TokenManager = instance ?: synchronized(this) {
            instance ?: TokenManager(openStorage(context.applicationContext), Dispatchers.IO, AndroidTokenLog)
                .also { instance = it }
        }

        private fun openStorage(context: Context): TokenStorage? =
            runCatching { AndroidKeystoreTokenStorage(context) }
                .onFailure { Log.e(TAG, "Secure token storage is unavailable", it) }
                .getOrNull()
    }

    /** Guards the stored records and [accounts] together. */
    private val lock = Any()

    /** A partial read must not be interpreted as evidence of disconnection. */
    var accountsLoadedSuccessfully: Boolean = storage != null
        private set

    private val _accounts = MutableStateFlow<Map<StreamingProvider, ProviderAccount>>(emptyMap())
    val accounts: StateFlow<Map<StreamingProvider, ProviderAccount>> = _accounts.asStateFlow()

    private val _pendingRemovals = MutableStateFlow<Map<StreamingProvider, String>>(emptyMap())

    /**
     * The sign-in of each provider whose account left [accounts] without its removal reaching
     * disk, so its record may come back after a restart. It is not a usable account; disconnecting
     * it again with [removeIfSameSignIn] retries and confirms the removal.
     */
    val pendingRemovals: StateFlow<Map<StreamingProvider, String>> = _pendingRemovals.asStateFlow()

    init {
        loadAll()
    }

    /** Stores a new sign-in, replacing any earlier account of its provider. */
    suspend fun saveNewSignIn(account: ProviderAccount): Boolean = write { store ->
        writeAccount(store, account)
    }

    /**
     * Saves refreshed tokens of [updated] only while its sign-in is still the stored one, so a
     * refresh that finishes after a newer sign-in never overwrites it.
     */
    suspend fun replaceIfSameSignIn(updated: ProviderAccount): Boolean = write { store ->
        updated.isSameSignIn(_accounts.value[updated.provider]) && writeAccount(store, updated)
    }

    /**
     * Removes the sign-in [signInId] of [provider] and returns true once no record of it can
     * remain on disk. Returns false while another sign-in is stored, or when the removal could
     * not be committed. A pending removal of [signInId] (see [pendingRemovals]) is retried.
     */
    suspend fun removeIfSameSignIn(provider: StreamingProvider, signInId: String): Boolean = write { store ->
        val stored = _accounts.value[provider]
        when {
            stored != null -> stored.signInId == signInId && removeStoredAccount(store, provider)
            _pendingRemovals.value[provider] == signInId -> commitRemoval(store, accountKeys(provider))
            // Nothing of this sign-in is stored, and no uncertain removal could have left it.
            else -> true
        }
    }

    /** Removes the account of [provider], whatever sign-in it is. */
    suspend fun removeAccount(provider: StreamingProvider): Boolean = write { store ->
        removeStoredAccount(store, provider)
    }

    fun getAccount(provider: StreamingProvider): ProviderAccount? = _accounts.value[provider]

    fun pendingRemoval(provider: StreamingProvider): String? = _pendingRemovals.value[provider]

    private suspend fun write(change: (TokenStorage) -> Boolean): Boolean {
        val store = storage ?: return false
        return withContext(ioDispatcher) {
            synchronized(lock) {
                runCatching { change(store) }
                    .onFailure { log.error("Failed to update secure account storage", it) }
                    .getOrDefault(false)
            }
        }
    }

    /** Called with [lock] held. */
    private fun writeAccount(store: TokenStorage, account: ProviderAccount): Boolean {
        if (commitRecord(store, account.provider, recordOf(account)) != Commit.WRITTEN) return false
        _accounts.update { it + (account.provider to account) }
        log.info("Account saved: ${account.provider.displayName}")
        return true
    }

    /** Called with [lock] held, or during construction. */
    private fun removeStoredAccount(store: TokenStorage, provider: StreamingProvider): Boolean {
        when (commitRecord(store, provider, accountKeys(provider).associateWith { null })) {
            Commit.WRITTEN -> Unit
            // Dropping an uncertain record (see commitRecord) is the removal that was asked for.
            Commit.DROPPED -> return true
            // The record may still be on disk, so its saved switch must stay.
            Commit.ROLLED_BACK, Commit.UNCERTAIN -> return false
        }
        _accounts.update { it - provider }
        log.info("Account removed: ${provider.displayName}")
        return true
    }

    /**
     * Commits [values] of the record of [provider]. Called with [lock] held, or during
     * construction.
     *
     * Android applies an edit in memory before writing it, and keeps it there when the commit
     * fails, so the next commit of any key would write it. After a failed commit the published
     * record is written back, so a failed sign-in can never reach disk later and outlive the
     * account whose switch the user saved. When that write fails too, the failed change may still
     * reach disk, so the record is dropped: a restart then finds no account, and no destination
     * can start on for a sign-in the user did not keep.
     */
    private fun commitRecord(
        store: TokenStorage,
        provider: StreamingProvider,
        values: Map<String, String?>,
    ): Commit {
        if (commitValues(store, values)) return Commit.WRITTEN
        val published = _accounts.value[provider]
        val restore = published?.let(::recordOf) ?: accountKeys(provider).associateWith { null }
        val restored = runCatching { commitValues(store, restore) }
            .onFailure { log.error("Failed to restore the ${provider.displayName} account", it) }
            .getOrDefault(false)
        if (restored) return Commit.ROLLED_BACK
        val dropped = runCatching { commitRemoval(store, accountKeys(provider)) }
            .onFailure { log.error("Failed to remove the ${provider.displayName} account", it) }
            .getOrDefault(false)
        if (published != null) {
            _accounts.update { it - provider }
            // Its record may still be on disk until a later commit confirms the removal.
            if (!dropped) _pendingRemovals.update { it + (provider to published.signInId) }
            log.info("Account dropped after a failed write: ${provider.displayName}")
        }
        return if (dropped) Commit.DROPPED else Commit.UNCERTAIN
    }

    /*
     * Every successful commit writes the whole in-memory state, where a dropped record's removal
     * was already applied (see commitRecord) or a newer record of its provider replaced it, so
     * it confirms every pending removal.
     */

    private fun commitValues(store: TokenStorage, values: Map<String, String?>): Boolean =
        store.writeAll(values).also { if (it) _pendingRemovals.value = emptyMap() }

    private fun commitRemoval(store: TokenStorage, names: List<String>): Boolean =
        store.removeAll(names).also { if (it) _pendingRemovals.value = emptyMap() }

    /** How [commitRecord] left a record. */
    private enum class Commit {
        /** The new values are on disk. */
        WRITTEN,
        /** The published record is on disk again. */
        ROLLED_BACK,
        /** The record is removed from disk. */
        DROPPED,
        /** Nothing could be committed; disk may hold the published record or the failed change. */
        UNCERTAIN,
    }

    private fun recordOf(account: ProviderAccount): Map<String, String?> {
        val key = account.provider.name
        return mapOf(
            "${key}_access_token" to account.accessToken,
            "${key}_refresh_token" to account.refreshToken,
            "${key}_expires_at" to account.expiresAtMs.toString(),
            "${key}_user_name" to account.userName,
            "${key}_channel_id" to account.channelId,
            "${key}_sign_in_id" to account.signInId,
        )
    }

    private fun accountKeys(provider: StreamingProvider): List<String> {
        val key = provider.name
        return listOf(
            "${key}_access_token",
            "${key}_refresh_token",
            "${key}_expires_at",
            "${key}_user_name",
            "${key}_channel_id",
            "${key}_sign_in_id",
        )
    }

    private fun loadAll() {
        val secureStorage = storage ?: return
        val loaded = mutableMapOf<StreamingProvider, ProviderAccount>()
        for (provider in StreamingProvider.entries) {
            val key = provider.name
            runCatching {
                val accessToken = secureStorage.read("${key}_access_token") ?: return@runCatching
                loaded[provider] = ProviderAccount(
                    provider = provider,
                    accessToken = accessToken,
                    refreshToken = secureStorage.read("${key}_refresh_token"),
                    expiresAtMs = secureStorage.read("${key}_expires_at")?.toLongOrNull() ?: 0,
                    userName = secureStorage.read("${key}_user_name").orEmpty(),
                    channelId = secureStorage.read("${key}_channel_id").orEmpty(),
                    // Accounts stored before sign-in IDs existed share one fixed ID; every new
                    // sign-in gets a random one, so it never matches.
                    signInId = secureStorage.read("${key}_sign_in_id") ?: LEGACY_SIGN_IN_ID,
                )
            }.onFailure {
                accountsLoadedSuccessfully = false
                log.error("Failed to decrypt ${provider.displayName} account", it)
                runCatching { removeStoredAccount(secureStorage, provider) }
            }
        }
        _accounts.value = loaded
        log.info("Loaded ${loaded.size} connected accounts")
    }
}

/** Logging seam so the token store can run in plain JVM tests. */
internal interface TokenLog {
    fun info(message: String)
    fun error(message: String, error: Throwable)
}

private object AndroidTokenLog : TokenLog {
    override fun info(message: String) {
        Log.i("TokenManager", message)
    }

    override fun error(message: String, error: Throwable) {
        Log.e("TokenManager", message, error)
    }
}
