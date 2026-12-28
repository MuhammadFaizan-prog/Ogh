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
        private const val PENDING_PREFIX = "pending_"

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

    /** Guards the stored records, [accounts], [pendingRemovals] and [unsaved] together. */
    private val lock = Any()

    /** A partial read must not be interpreted as evidence of disconnection. */
    var accountsLoadedSuccessfully: Boolean = storage != null
        private set

    private val _accounts = MutableStateFlow<Map<StreamingProvider, ProviderAccount>>(emptyMap())
    val accounts: StateFlow<Map<StreamingProvider, ProviderAccount>> = _accounts.asStateFlow()

    private val _pendingRemovals = MutableStateFlow<Map<StreamingProvider, List<PendingRemoval>>>(emptyMap())

    /**
     * For each provider, the sign-ins whose removal is not finished (see [PendingRemoval]),
     * oldest first; a provider without any is absent. None is a usable account; disconnecting one
     * with [removeIfSameSignIn] finishes its removal. One can exist beside a stored account of the
     * same provider, such as an unfinished sign-in left by process death or tokens renewed while a
     * replaced sign-in was being revoked.
     */
    val pendingRemovals: StateFlow<Map<StreamingProvider, List<PendingRemoval>>> = _pendingRemovals.asStateFlow()

    /**
     * Pending removals whose tokens are held only in memory: each record could not be written to
     * its own slot, or was dropped from disk by a failed write. [saveRetainedTokens] retries.
     */
    private val unsaved = mutableSetOf<Pair<StreamingProvider, String>>()

    init {
        loadAll()
    }

    /**
     * Stores a new sign-in, replacing any earlier account of its provider, while [isCurrent]
     * holds. The record is first written to its own pending slot, which is never loaded as an
     * account, and is tracked as a pending removal from then on; it becomes the account only
     * through one commit made after [isCurrent] is checked again. A Connect that supersedes it
     * before that commit begins keeps it from becoming the account, also when the process dies or
     * storage fails before its pending record is removed (see [loadAll]); when the acceptance
     * commit fails or throws, the sign-in stays a pending removal holding its tokens. Returns
     * false when it was superseded or could not be stored.
     */
    suspend fun saveNewSignIn(account: ProviderAccount, isCurrent: () -> Boolean = { true }): Boolean =
        write { store ->
            if (!isCurrent()) return@write false
            val provider = account.provider
            val id = account.signInId
            val written = pendingRecordOf(account) + indexWith(provider, savedPendingIds(provider) + id)
            if (commitRecord(store, provider, written) != Commit.WRITTEN) return@write false
            // On disk in its own slot now, so it stays revocable whatever happens next.
            putPending(provider, PendingRemoval(id, account), saved = true)
            if (!isCurrent()) {
                discardPending(store, provider, id)
                return@write false
            }
            val accept = recordOf(account) + nulls(pendingKeys(provider, id)) +
                indexWith(provider, savedPendingIds(provider) - id)
            val accepted = runCatching { commitRecord(store, provider, accept) }
                .onFailure { log.error("Failed to accept a new ${provider.displayName} sign-in", it) }
                .getOrDefault(Commit.UNCERTAIN)
            accepted == Commit.WRITTEN && publish(account)
        }

    /**
     * Saves refreshed tokens of [updated] only while its sign-in is still the stored one, so a
     * refresh that finishes after a newer sign-in never overwrites it.
     */
    suspend fun replaceIfSameSignIn(updated: ProviderAccount): Boolean = write { store ->
        updated.isSameSignIn(_accounts.value[updated.provider]) && writeAccount(store, updated)
    }

    /**
     * Keeps [rotated], tokens that a refresh made while revoking issued in place of its sign-in's
     * old, now consumed ones, so a revocation that then fails can be retried with them. They are
     * held in memory first, as the tokens to revoke for that sign-in ([tokensToRevoke]), then
     * written: into the stored account when its sign-in is still stored, otherwise into a pending
     * removal of their own, also when a newer sign-in replaced that account meanwhile. Returns
     * whether they reached disk; when they did not, [saveRetainedTokens] retries.
     */
    suspend fun keepRotatedTokens(rotated: ProviderAccount): Boolean = write { store ->
        val provider = rotated.provider
        // Held before any write, so a failed or thrown write cannot lose them.
        putPending(provider, PendingRemoval(rotated.signInId, rotated), saved = false)
        saveHeldTokens(store, provider, rotated)
    }

    /**
     * Whether [rotated] is kept for its sign-in's retry, on disk or in memory, after
     * [keepRotatedTokens]. A revocation must not use renewed tokens nobody keeps.
     */
    suspend fun retainRotatedTokens(rotated: ProviderAccount): Boolean =
        keepRotatedTokens(rotated) || tokensToRevoke(rotated.provider, rotated.signInId) == rotated

    /**
     * Writes the tokens a pending removal of [signInId] holds only in memory (see
     * [keepRotatedTokens]). Returns whether nothing of that sign-in is left only in memory.
     */
    suspend fun saveRetainedTokens(provider: StreamingProvider, signInId: String): Boolean = write { store ->
        if ((provider to signInId) !in unsaved) return@write true
        val held = pendingOf(provider).firstOrNull { it.signInId == signInId }?.accountToRevoke
            ?: return@write true
        saveHeldTokens(store, provider, held)
    }

    /**
     * The tokens that revoke the sign-in [signInId] of [provider]: those a pending removal holds,
     * which are newer when a refresh made while revoking rotated them, or else the stored
     * account's. Null when nothing of that sign-in is left to revoke.
     */
    fun tokensToRevoke(provider: StreamingProvider, signInId: String): ProviderAccount? =
        pendingOf(provider).firstOrNull { it.signInId == signInId }?.accountToRevoke
            ?: _accounts.value[provider]?.takeIf { it.signInId == signInId }

    /**
     * Removes the sign-in [signInId] of [provider], the stored account or a pending removal, and
     * returns true once no record of it can remain on disk. Returns false while another sign-in
     * is stored and nothing of [signInId] is pending, or when the removal could not be committed.
     */
    suspend fun removeIfSameSignIn(provider: StreamingProvider, signInId: String): Boolean = write { store ->
        val stored = _accounts.value[provider]
        val ownsAccount = stored?.signInId == signInId
        val pending = pendingOf(provider).any { it.signInId == signInId }
        // Nothing of this sign-in is stored, and no uncertain removal could have left it.
        if (!ownsAccount && !pending) return@write stored == null
        // Without a stored account its slot may still hold this sign-in's unconfirmed record.
        val accountSlot = if (stored == null || ownsAccount) nulls(accountKeys(provider)) else emptyMap()
        val values = accountSlot + nulls(pendingKeys(provider, signInId)) +
            indexWith(provider, savedPendingIds(provider) - signInId)
        when (commitRecord(store, provider, values)) {
            Commit.WRITTEN, Commit.DROPPED -> {
                if (ownsAccount) {
                    _accounts.update { it - provider }
                    log.info("Account removed: ${provider.displayName}")
                }
                dropPending(provider, signInId)
                true
            }
            Commit.ROLLED_BACK, Commit.UNCERTAIN -> false
        }
    }

    /**
     * Removes the pending record of [signInId], once revoked, while another sign-in of [provider]
     * is stored: a revocation that a replacement overlapped leaves nothing behind.
     */
    suspend fun forgetRevokedPending(provider: StreamingProvider, signInId: String): Boolean = write { store ->
        val stored = _accounts.value[provider] ?: return@write false
        if (stored.signInId == signInId || pendingOf(provider).none { it.signInId == signInId }) return@write false
        val values = nulls(pendingKeys(provider, signInId)) + indexWith(provider, savedPendingIds(provider) - signInId)
        (commitRecord(store, provider, values) == Commit.WRITTEN).also { if (it) dropPending(provider, signInId) }
    }

    /** Removes the account of [provider], whatever sign-in it is. */
    suspend fun removeAccount(provider: StreamingProvider): Boolean = write { store ->
        removeStoredAccount(store, provider)
    }

    fun getAccount(provider: StreamingProvider): ProviderAccount? = _accounts.value[provider]

    /** The oldest pending removal of [provider] (see [pendingRemovals]). */
    fun pendingRemoval(provider: StreamingProvider): PendingRemoval? = pendingOf(provider).firstOrNull()

    /** Every pending removal of [provider], oldest first. */
    fun pendingRemovalsOf(provider: StreamingProvider): List<PendingRemoval> = pendingOf(provider)

    private fun pendingOf(provider: StreamingProvider): List<PendingRemoval> =
        _pendingRemovals.value[provider].orEmpty()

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
     * Writes [held], tokens a pending removal holds in memory: into the stored account while its
     * sign-in is stored, which then holds them, or into the pending slot of that sign-in. Called
     * with [lock] held.
     */
    private fun saveHeldTokens(store: TokenStorage, provider: StreamingProvider, held: ProviderAccount): Boolean {
        val id = held.signInId
        if (held.isSameSignIn(_accounts.value[provider])) {
            if (!writeAccount(store, held)) return false
            dropPending(provider, id)
            return true
        }
        val values = pendingRecordOf(held) + indexWith(provider, savedPendingIds(provider) + id)
        if (commitRecord(store, provider, values) != Commit.WRITTEN) return false
        putPending(provider, PendingRemoval(id, held), saved = true)
        return true
    }

    /**
     * Called with [lock] held, once the record of [account] is on disk. A new sign-in replaces
     * the record an unfinished removal may have left in its provider's account slot, and its own
     * pending record is gone; pending removals holding tokens stay until they are disconnected.
     */
    private fun publish(account: ProviderAccount, newSignIn: Boolean = true): Boolean {
        val provider = account.provider
        _accounts.update { it + (provider to account) }
        if (newSignIn) {
            updatePending(provider) { list ->
                list.filter { it.accountToRevoke != null && it.signInId != account.signInId }
            }
            unsaved -= provider to account.signInId
        }
        log.info("Account saved: ${provider.displayName}")
        return true
    }

    /**
     * Removes the pending record of [signInId], a sign-in superseded before it became the
     * account. Called with [lock] held. When that cannot be committed, its record is written back
     * or kept in memory, so it stays a pending removal holding its tokens, which nobody revoked,
     * until it is disconnected.
     */
    private fun discardPending(store: TokenStorage, provider: StreamingProvider, signInId: String) {
        val values = nulls(pendingKeys(provider, signInId)) + indexWith(provider, savedPendingIds(provider) - signInId)
        val discarded = runCatching { commitRecord(store, provider, values) }
            .onFailure { log.error("Failed to discard a superseded ${provider.displayName} sign-in", it) }
            .getOrDefault(Commit.UNCERTAIN)
        if (discarded == Commit.WRITTEN) dropPending(provider, signInId)
    }

    /** Called with [lock] held, or during construction. */
    private fun removeStoredAccount(store: TokenStorage, provider: StreamingProvider): Boolean {
        when (commitRecord(store, provider, nulls(accountKeys(provider)))) {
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
     * Commits [values] of the records of [provider]. Called with [lock] held, or during
     * construction.
     *
     * Android applies an edit in memory before writing it, and keeps it there when the commit
     * fails, so the next commit of any key would write it. After a failed commit every record the
     * change touched is written back as it was: the published account, and each pending record
     * that was on disk, while pending records the change introduced are removed again; pending
     * records it did not touch are left alone. When that write fails too, the failed change may
     * still reach disk, so the account record is dropped and so is every pending record the change
     * touched, whose tokens stay held in memory: a restart then finds no account, and no
     * destination can start on for a sign-in the user did not keep.
     */
    private fun commitRecord(
        store: TokenStorage,
        provider: StreamingProvider,
        values: Map<String, String?>,
    ): Commit {
        if (commitValues(store, values)) return Commit.WRITTEN
        val published = _accounts.value[provider]
        val touched = touchedPendingIds(provider, values)
        val saved = savedPendingIds(provider)
        val heldOnDisk = pendingOf(provider).filter { it.signInId in touched && it.signInId in saved }
        val restore = (published?.let(::recordOf) ?: nulls(accountKeys(provider))) +
            touched.flatMap { pendingKeys(provider, it) }.associateWith { null } +
            heldOnDisk.mapNotNull { it.accountToRevoke }.fold(emptyMap<String, String?>()) { acc, held ->
                acc + pendingRecordOf(held)
            } +
            indexWith(provider, saved)
        val restored = runCatching { commitValues(store, restore) }
            .onFailure { log.error("Failed to restore the ${provider.displayName} account", it) }
            .getOrDefault(false)
        if (restored) return Commit.ROLLED_BACK
        val drop = nulls(accountKeys(provider)) + touched.flatMap { pendingKeys(provider, it) }.associateWith { null } +
            indexWith(provider, saved - touched)
        val dropped = runCatching { commitValues(store, drop) }
            .onFailure { log.error("Failed to remove the ${provider.displayName} account", it) }
            .getOrDefault(false)
        // Tokens whose record may be gone from disk are now held only in memory.
        pendingOf(provider).filter { it.signInId in touched && it.accountToRevoke != null }
            .forEach { unsaved += provider to it.signInId }
        if (published != null) {
            _accounts.update { it - provider }
            // A failed removal was asked for after revocation. A failed write, such as a
            // replacement, drops an account nobody revoked, so its tokens are kept for that.
            val accountValues = accountKeys(provider).filter { it in values }
            val removing = accountValues.isNotEmpty() && accountValues.all { values[it] == null }
            if (!dropped || !removing) {
                val entry = PendingRemoval(published.signInId, published.takeUnless { removing })
                // Renewed tokens already held for this sign-in are newer than the published ones.
                if (pendingOf(provider).none { it.signInId == published.signInId && it.accountToRevoke != null }) {
                    putPending(provider, entry, saved = false)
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

    private fun confirmPendingRemovals() {
        _pendingRemovals.update { all ->
            all.mapValues { (_, list) -> list.filter { it.accountToRevoke != null } }.filterValues { it.isNotEmpty() }
        }
    }

    /**
     * Adds [entry] to the pending removals of [provider], replacing one of the same sign-in, and
     * records whether its tokens are on disk in its own slot. Called with [lock] held.
     */
    private fun putPending(provider: StreamingProvider, entry: PendingRemoval, saved: Boolean) {
        updatePending(provider) { list ->
            val index = list.indexOfFirst { it.signInId == entry.signInId }
            if (index < 0) list + entry else list.toMutableList().also { it[index] = entry }
        }
        val key = provider to entry.signInId
        if (saved || entry.accountToRevoke == null) unsaved -= key else unsaved += key
    }

    /** Called with [lock] held. */
    private fun dropPending(provider: StreamingProvider, signInId: String) {
        updatePending(provider) { list -> list.filter { it.signInId != signInId } }
        unsaved -= provider to signInId
    }

    private fun updatePending(provider: StreamingProvider, change: (List<PendingRemoval>) -> List<PendingRemoval>) {
        _pendingRemovals.update { all ->
            val list = change(all[provider].orEmpty())
            if (list.isEmpty()) all - provider else all + (provider to list)
        }
    }

    /** Sign-ins of [provider] whose pending record is on disk in its own slot. */
    private fun savedPendingIds(provider: StreamingProvider): List<String> =
        pendingOf(provider).filter { it.accountToRevoke != null && (provider to it.signInId) !in unsaved }
            .map { it.signInId }

    /** Sign-ins of [provider] whose pending slot [values] writes or removes. */
    private fun touchedPendingIds(provider: StreamingProvider, values: Map<String, String?>): Set<String> {
        val suffix = "_${provider.name}_access_token"
        return values.keys.filter { it.startsWith(PENDING_PREFIX) && it.endsWith(suffix) }
            .mapTo(mutableSetOf()) { it.removePrefix(PENDING_PREFIX).removeSuffix(suffix) }
    }

    /** How [commitRecord] left a record. */
    private enum class Commit {
        /** The new values are on disk. */
        WRITTEN,
        /** The records the change touched are on disk as they were. */
        ROLLED_BACK,
        /** The account record and the pending records the change touched are removed from disk. */
        DROPPED,
        /** Nothing could be committed; disk may hold the earlier records or the failed change. */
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

    /** The record of a sign-in in its own pending slot; never loaded as an account (see [loadAll]). */
    private fun pendingRecordOf(account: ProviderAccount): Map<String, String?> =
        recordOf(account).mapKeys { (name, _) -> pendingPrefix(account.signInId) + name }

    private fun pendingPrefix(signInId: String) = "$PENDING_PREFIX${signInId}_"

    private fun pendingKeys(provider: StreamingProvider, signInId: String): List<String> =
        accountKeys(provider).map { pendingPrefix(signInId) + it }

    /** The list of sign-ins of [provider] with a pending record, so each can be found on restart. */
    private fun indexKey(provider: StreamingProvider) = "${PENDING_PREFIX}${provider.name}_sign_in_ids"

    private fun indexWith(provider: StreamingProvider, signInIds: Collection<String>): Map<String, String?> =
        mapOf(indexKey(provider) to signInIds.distinct().joinToString(",").ifEmpty { null })

    private fun nulls(names: List<String>): Map<String, String?> = names.associateWith { null }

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
     * Loads every stored account. A pending record, left by a sign-in that never became the
     * account because it was superseded or the process died first, or holding tokens renewed
     * while a sign-in was revoked, is never loaded as an account: it is a pending removal holding
     * its tokens, so it can be revoked and removed.
     */
    private fun loadAll() {
        val secureStorage = storage ?: return
        val loaded = mutableMapOf<StreamingProvider, ProviderAccount>()
        val pending = mutableMapOf<StreamingProvider, List<PendingRemoval>>()
        for (provider in StreamingProvider.entries) {
            runCatching {
                readRecord(secureStorage, provider, provider.name)?.let { loaded[provider] = it }
            }.onFailure {
                accountsLoadedSuccessfully = false
                log.error("Failed to decrypt ${provider.displayName} account", it)
                runCatching { removeStoredAccount(secureStorage, provider) }
            }
            val ids = runCatching { secureStorage.read(indexKey(provider)) }
                .onFailure { log.error("Failed to read unfinished ${provider.displayName} removals", it) }
                .getOrNull()?.split(',')?.filter { it.isNotEmpty() }.orEmpty()
            val entries = ids.mapNotNull { id ->
                runCatching {
                    readRecord(secureStorage, provider, pendingPrefix(id) + provider.name)
                        ?.let { PendingRemoval(id, it.copy(signInId = id)) }
                }.onFailure {
                    log.error("Failed to decrypt an unfinished ${provider.displayName} removal", it)
                }.getOrNull()
            }
            if (entries.isNotEmpty()) pending[provider] = entries
        }
        _accounts.value = loaded
        _pendingRemovals.value = pending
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
 * A sign-in whose removal is not finished. Without [accountToRevoke], its account left
 * [TokenManager.accounts] after revocation and its record may still be on disk until a later
 * commit confirms the removal. With it, nobody revoked those tokens yet: an earlier account that a
 * failed write dropped, an unfinished sign-in, or tokens renewed while its sign-in was revoked.
 * Disconnecting it revokes those tokens and finishes the removal.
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
