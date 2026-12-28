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
        private const val STAGED_PREFIX = "staged_"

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

    private val _pendingRemovals = MutableStateFlow<Map<StreamingProvider, PendingRemoval>>(emptyMap())

    /**
     * Each provider whose account left [accounts] without a finished removal (see
     * [PendingRemoval]). It is not a usable account; disconnecting it with [removeIfSameSignIn]
     * finishes the removal.
     */
    val pendingRemovals: StateFlow<Map<StreamingProvider, PendingRemoval>> = _pendingRemovals.asStateFlow()

    init {
        loadAll()
    }

    /**
     * Stores a new sign-in, replacing any earlier account of its provider, while [isCurrent]
     * holds. The record is first written as a staged copy, which is never loaded as an account,
     * and becomes the account only through one commit made after [isCurrent] is checked again,
     * so a sign-in superseded during the write never becomes the account, also when the process
     * dies or storage fails before its staged copy is removed (see [loadAll]). Returns false
     * when it was superseded or could not be stored.
     */
    suspend fun saveNewSignIn(account: ProviderAccount, isCurrent: () -> Boolean = { true }): Boolean =
        write { store ->
            if (!isCurrent()) return@write false
            val provider = account.provider
            if (commitRecord(store, provider, stagedRecordOf(account)) != Commit.WRITTEN) return@write false
            if (!isCurrent()) {
                discardStaged(store, account)
                return@write false
            }
            commitRecord(store, provider, recordOf(account) + stagedKeys(provider).associateWith { null }) ==
                Commit.WRITTEN && publish(account)
        }

    /**
     * Saves refreshed tokens of [updated] only while its sign-in is still the stored one, so a
     * refresh that finishes after a newer sign-in never overwrites it.
     */
    suspend fun replaceIfSameSignIn(updated: ProviderAccount): Boolean = write { store ->
        updated.isSameSignIn(_accounts.value[updated.provider]) && writeAccount(store, updated)
    }

    /**
     * Keeps [rotated], tokens that a refresh made while revoking replaced its sign-in's old ones
     * with, so a revocation that then fails can be retried with them: the stored account is
     * updated, or the tokens held by a pending removal of the same sign-in, also on disk as a
     * staged record. Returns whether they reached disk.
     */
    suspend fun keepRotatedTokens(rotated: ProviderAccount): Boolean = write { store ->
        val provider = rotated.provider
        val pending = _pendingRemovals.value[provider]
        when {
            rotated.isSameSignIn(_accounts.value[provider]) -> writeAccount(store, rotated)
            pending?.accountToRevoke != null && pending.signInId == rotated.signInId -> {
                _pendingRemovals.update { it + (provider to PendingRemoval(rotated.signInId, rotated)) }
                commitValues(store, stagedRecordOf(rotated))
            }
            else -> false
        }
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
            _pendingRemovals.value[provider]?.signInId == signInId ->
                commitRemoval(store, accountKeys(provider) + stagedKeys(provider)).also { removed ->
                    if (removed) _pendingRemovals.update { it - provider }
                }
            // Nothing of this sign-in is stored, and no uncertain removal could have left it.
            else -> true
        }
    }

    /** Removes the account of [provider], whatever sign-in it is. */
    suspend fun removeAccount(provider: StreamingProvider): Boolean = write { store ->
        removeStoredAccount(store, provider)
    }

    fun getAccount(provider: StreamingProvider): ProviderAccount? = _accounts.value[provider]

    fun pendingRemoval(provider: StreamingProvider): PendingRemoval? = _pendingRemovals.value[provider]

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
    private fun writeAccount(store: TokenStorage, account: ProviderAccount): Boolean =
        commitRecord(store, account.provider, recordOf(account)) == Commit.WRITTEN &&
            publish(account, newSignIn = false)

    /**
     * Called with [lock] held, once the record of [account] is on disk. New tokens of the stored
     * sign-in ([newSignIn] false) keep a pending removal of its provider, which can then only be
     * an unfinished sign-in's staged record.
     */
    private fun publish(account: ProviderAccount, newSignIn: Boolean = true): Boolean {
        _accounts.update { it + (account.provider to account) }
        // A new sign-in replaces an unfinished removal of its provider like any earlier account.
        if (newSignIn) _pendingRemovals.update { it - account.provider }
        log.info("Account saved: ${account.provider.displayName}")
        return true
    }

    /**
     * Removes the staged record of [account], a sign-in superseded before it became the account.
     * Called with [lock] held. When that cannot be committed, the staged record may stay on disk;
     * it is never loaded as an account, and stays a pending removal holding its tokens, which
     * nobody revoked, until it is disconnected.
     */
    private fun discardStaged(store: TokenStorage, account: ProviderAccount) {
        val provider = account.provider
        val discarded = runCatching { commitValues(store, stagedKeys(provider).associateWith { null }) }
            .onFailure { log.error("Failed to discard a superseded ${provider.displayName} sign-in", it) }
            .getOrDefault(false)
        if (discarded) return
        _pendingRemovals.update {
            if (provider in it) it else it + (provider to PendingRemoval(account.signInId, account))
        }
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
        // A failed staged write is undone with the rest; no staged record is kept on purpose.
        val restore = (published?.let(::recordOf) ?: accountKeys(provider).associateWith { null }) +
            stagedKeys(provider).associateWith { null }
        val restored = runCatching { commitValues(store, restore) }
            .onFailure { log.error("Failed to restore the ${provider.displayName} account", it) }
            .getOrDefault(false)
        if (restored) return Commit.ROLLED_BACK
        val dropped = runCatching { commitRemoval(store, accountKeys(provider) + stagedKeys(provider)) }
            .onFailure { log.error("Failed to remove the ${provider.displayName} account", it) }
            .getOrDefault(false)
        if (published != null) {
            _accounts.update { it - provider }
            // A failed removal was asked for after revocation. A failed write, such as a
            // replacement, drops an account nobody revoked, so its tokens are kept for that.
            val removing = values.values.all { it == null }
            if (!dropped || !removing) {
                _pendingRemovals.update {
                    it + (provider to PendingRemoval(published.signInId, published.takeUnless { removing }))
                }
            }
            log.info("Account dropped after a failed write: ${provider.displayName}")
        }
        return if (dropped) Commit.DROPPED else Commit.UNCERTAIN
    }

    /*
     * Every successful commit writes the whole in-memory state, where a dropped record's removal
     * was already applied (see commitRecord) or a newer record of its provider replaced it, so
     * it confirms every pending removal on disk. One that still holds tokens to revoke stays
     * until it is disconnected.
     */

    private fun commitValues(store: TokenStorage, values: Map<String, String?>): Boolean =
        store.writeAll(values).also { if (it) confirmPendingRemovals() }

    private fun commitRemoval(store: TokenStorage, names: List<String>): Boolean =
        store.removeAll(names).also { if (it) confirmPendingRemovals() }

    private fun confirmPendingRemovals() {
        _pendingRemovals.update { pending -> pending.filterValues { it.accountToRevoke != null } }
    }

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

    /** A sign-in written before it is accepted; never loaded as an account (see [loadAll]). */
    private fun stagedRecordOf(account: ProviderAccount): Map<String, String?> =
        recordOf(account).mapKeys { (name, _) -> STAGED_PREFIX + name }

    private fun stagedKeys(provider: StreamingProvider): List<String> = accountKeys(provider).map { STAGED_PREFIX + it }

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

    /**
     * Loads every stored account. A staged record left by a sign-in that never became the
     * account, because it was superseded or the process died first, is never loaded as an
     * account: it is a pending removal holding its tokens, so it can be revoked and removed.
     */
    private fun loadAll() {
        val secureStorage = storage ?: return
        val loaded = mutableMapOf<StreamingProvider, ProviderAccount>()
        val staged = mutableMapOf<StreamingProvider, PendingRemoval>()
        for (provider in StreamingProvider.entries) {
            runCatching {
                readRecord(secureStorage, provider, provider.name)?.let { loaded[provider] = it }
            }.onFailure {
                accountsLoadedSuccessfully = false
                log.error("Failed to decrypt ${provider.displayName} account", it)
                runCatching { removeStoredAccount(secureStorage, provider) }
            }
            runCatching {
                readRecord(secureStorage, provider, STAGED_PREFIX + provider.name)?.let {
                    staged[provider] = PendingRemoval(it.signInId, it)
                }
            }.onFailure {
                log.error("Failed to decrypt an unfinished ${provider.displayName} sign-in", it)
                runCatching { commitRemoval(secureStorage, stagedKeys(provider)) }
            }
        }
        _accounts.value = loaded
        _pendingRemovals.value = staged
        log.info("Loaded ${loaded.size} connected accounts")
    }

    private fun readRecord(store: TokenStorage, provider: StreamingProvider, key: String): ProviderAccount? {
        val accessToken = store.read("${key}_access_token") ?: return null
        return ProviderAccount(
            provider = provider,
            accessToken = accessToken,
            refreshToken = store.read("${key}_refresh_token"),
            expiresAtMs = store.read("${key}_expires_at")?.toLongOrNull() ?: 0,
            userName = store.read("${key}_user_name").orEmpty(),
            channelId = store.read("${key}_channel_id").orEmpty(),
            // Accounts stored before sign-in IDs existed share one fixed ID; every new
            // sign-in gets a random one, so it never matches.
            signInId = store.read("${key}_sign_in_id") ?: LEGACY_SIGN_IN_ID,
        )
    }
}

/**
 * A sign-in whose account left [TokenManager.accounts] before its removal was finished: its
 * record may still be on disk until a later commit confirms the removal, or, when storage dropped
 * it after a failed write such as a replacement, [accountToRevoke] holds its tokens, which were
 * never revoked. Disconnecting it revokes those tokens and confirms the removal.
 */
data class PendingRemoval(val signInId: String, val accountToRevoke: ProviderAccount?)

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
