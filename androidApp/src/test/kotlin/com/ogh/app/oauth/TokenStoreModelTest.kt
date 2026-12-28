package com.ogh.app.oauth

import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamingProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.random.Random
import kotlin.test.fail

/**
 * Model-based test of the account store. Each seed runs a random sequence, for both providers,
 * of sign-ins (current or superseded), refreshes, switch changes, Disconnects whose revocation
 * runs while other steps interleave (with Twitch token renewal), restarts, unreadable states,
 * and storage failures injected into any write: a failed commit, two failed commits, a thrown
 * write, and a failed commit whose restore throws. After every step it checks the invariants:
 *
 * 1. At most one sign-in per provider is the account, and it is the newest successful sign-in,
 *    unless it was removed since, or a write whose result is unknown made it a pending removal.
 * 2. A sign-in that is not the account is never published as one.
 * 3. Every sign-in that reached disk is still stored, as the account or a pending removal, until
 *    a removal of it is confirmed or a new sign-in of the same channel took it over; nothing is
 *    silently dropped.
 * 5. A switch is only ever bound to the account's sign-in.
 * 6. A restart from what is on disk publishes the same state.
 *
 * and that finishing a Disconnect touches only the sign-in it captured when it was pressed.
 * Invariant 4, the session's destination list, is checked by the view model's model test.
 * A failing seed is reproduced by running [runSeed] with it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TokenStoreModelTest {

    @Test
    fun randomSequences_keepTheInvariants() = runTest {
        for (seed in 0 until SEEDS) runSeed(seed.toLong(), STEPS)
    }

    /** Seeds kept from earlier failures, run on every build. */
    @Test
    fun regressionSeeds_keepTheInvariants() = runTest {
        for (seed in REGRESSION_SEEDS) runSeed(seed, STEPS)
    }

    private class Removal(val provider: StreamingProvider, val target: RemovalTarget, val revokes: Boolean)

    private suspend fun TestScope.runSeed(seed: Long, steps: Int) {
        val random = Random(seed)
        var disk = FakeTokenStorage()
        var tokens = store(disk)
        val latest = mutableMapOf<StreamingProvider, String?>()
        val mayHaveLostAccount = mutableSetOf<StreamingProvider>()
        val everStored = mutableMapOf<String, StreamingProvider>()
        val removed = mutableSetOf<String>()
        val inFlight = mutableListOf<Removal>()
        var unreadableSteps = 0
        var counter = 0
        val trace = mutableListOf<String>()

        fun check(condition: Boolean, message: () -> String) {
            if (!condition) fail("seed $seed: ${message()}\n" + trace.takeLast(15).joinToString("\n"))
        }

        fun injectFailure() {
            when (random.nextInt(20)) {
                0 -> disk.commitsToFail = 1
                1 -> disk.commitsToFail = 2
                2 -> disk.writesToThrow = 1
                3 -> {
                    disk.commitsToFail = 1
                    val failing = disk
                    failing.beforeCommit = { failing.beforeCommit = null; failing.writesToThrow = 1 }
                }
            }
        }

        fun clearFailures() {
            disk.commitsToFail = 0
            disk.writesToThrow = 0
            disk.beforeCommit = null
        }

        fun account(provider: StreamingProvider): ProviderAccount {
            counter += 1
            return ProviderAccount(provider, "access-$counter", "refresh-$counter", counter.toLong(), "user-$counter")
        }

        repeat(steps) { step ->
            val provider = StreamingProvider.entries[random.nextInt(2)]
            val before = StreamingProvider.entries.associateWith { tokens.stateOf(it) }
            when (val action = random.nextInt(100)) {
                in 0..24 -> {
                    // Sometimes the same channel signs in again, which hands the account over.
                    val sameChannel = tokens.getAccount(provider)?.takeIf { random.nextInt(4) == 0 }
                    val signIn = account(provider).copy(channelId = sameChannel?.channelId ?: "channel-$counter")
                    val current = random.nextInt(6) != 0
                    injectFailure()
                    val saved = tokens.saveNewSignIn(signIn) { current }
                    clearFailures()
                    trace += "$step sign in ${provider.name} ${signIn.signInId} current=$current saved=$saved"
                    check(!saved || current) { "a superseded sign-in was stored" }
                    if (saved) {
                        // A same-channel account is handed over to the new sign-in.
                        sameChannel?.let { removed += it.signInId }
                        latest[provider] = signIn.signInId
                        mayHaveLostAccount -= provider
                    }
                }
                in 25..34 -> {
                    val active = tokens.getAccount(provider)
                    if (active != null) {
                        injectFailure()
                        val refreshed = active.copy(accessToken = "${active.accessToken}+", expiresAtMs = active.expiresAtMs + 1)
                        val saved = tokens.replaceIfSameSignIn(refreshed)
                        clearFailures()
                        trace += "$step refresh ${provider.name} saved=$saved"
                    }
                }
                in 35..44 -> {
                    val active = tokens.getAccount(provider)
                    if (active != null) {
                        injectFailure()
                        val enabled = random.nextBoolean()
                        val saved = runCatching { tokens.destinationSwitches().setEnabled(provider, active.signInId, enabled) }
                        clearFailures()
                        trace += "$step switch ${provider.name} $enabled saved=${saved.isSuccess}"
                    }
                }
                in 45..59 -> {
                    // Disconnect pressed: the sign-in to remove is captured now.
                    val target = removalTarget(tokens.stateOf(provider))
                    if (target != null && inFlight.none { it.provider == provider }) {
                        inFlight += Removal(provider, target, revokes = random.nextInt(4) != 0)
                        trace += "$step disconnect ${provider.name} ${target.signInId} earlier=${target.earlier}"
                    }
                }
                in 60..79 -> {
                    // A revocation finishes, possibly after other steps ran.
                    val removal = inFlight.firstOrNull { it.provider == provider }
                    if (removal != null) {
                        inFlight -= removal
                        val id = removal.target.signInId
                        val stateBefore = tokens.stateOf(provider)
                        var revoked = removal.revokes
                        if (provider == StreamingProvider.TWITCH && random.nextBoolean()) {
                            // The access token was rejected: the refresh token is exchanged first.
                            injectFailure()
                            val began = tokens.beginRenewal(removal.target.tokens)
                            clearFailures()
                            if (!began) {
                                revoked = false
                            } else {
                                val renewed = account(provider).copy(signInId = id)
                                injectFailure()
                                val kept = tokens.retainRotatedTokens(renewed)
                                clearFailures()
                                if (!kept) revoked = false
                                // Kept means stored, so a failed revocation can be retried with them.
                                if (kept) {
                                    check(tokens.tokensToRevoke(provider, id) == renewed) { "renewed tokens of $id not kept" }
                                    if (!tokens.hasUncertainState) {
                                        check(store(disk.restarted()).tokensToRevoke(provider, id) == renewed) {
                                            "renewed tokens of $id not on disk"
                                        }
                                    }
                                }
                                trace += "$step renew ${provider.name} $id kept=$kept"
                            }
                        }
                        val done = if (!revoked) {
                            false
                        } else {
                            injectFailure()
                            val result = if (removal.target.earlier) {
                                tokens.forgetRevokedPending(provider, id)
                            } else {
                                tokens.removeIfSameSignIn(provider, id)
                            }
                            clearFailures()
                            result
                        }
                        trace += "$step finish removal ${provider.name} $id revoked=$revoked done=$done"
                        if (done) {
                            removed += id
                            if (latest[provider] == id) latest[provider] = null
                        }
                        // Only the captured sign-in is touched.
                        val stateAfter = tokens.stateOf(provider)
                        if (!tokens.hasUncertainState) {
                            for (record in stateBefore.signIns.filter { it.signInId != id }) {
                                check(stateAfter.record(record.signInId)?.signInId == record.signInId) {
                                    "removing $id touched ${record.signInId}"
                                }
                            }
                            if (removal.target.earlier || stateBefore.active != id) {
                                check(stateAfter.active == stateBefore.active) { "removing $id changed the account" }
                            }
                        }
                    }
                }
                in 80..89 -> {
                    trace += "$step restart"
                    inFlight.clear()
                    if (tokens.hasUncertainState) {
                        // Either state may be on disk; the account can only have become unknown.
                        mayHaveLostAccount += StreamingProvider.entries
                    }
                    disk = disk.restarted()
                    if (unreadableSteps == 0 && random.nextInt(5) == 0) {
                        disk.unreadable += "provider_state_${provider.name}"
                        unreadableSteps = 1 + random.nextInt(6)
                        trace += "$step ${provider.name} state unreadable"
                    }
                    tokens = store(disk)
                }
                else -> {
                    if (unreadableSteps > 0) {
                        unreadableSteps -= 1
                        if (unreadableSteps == 0) {
                            disk.unreadable.clear()
                            for (p in StreamingProvider.entries) {
                                check(tokens.readPendingAgain(p, TokenManager.UNREADABLE_SIGN_IN_ID)) { "state stayed unreadable" }
                            }
                            trace += "$step state readable again"
                        }
                    }
                    trace += "$step idle (action $action)"
                }
            }
            if (tokens.hasUncertainState) mayHaveLostAccount += StreamingProvider.entries.filter { tokens.stateOf(it) != before[it] }

            val unreadable = disk.unreadable.isNotEmpty()
            // What is stored, read as a restarted process would once it can be read.
            val readable = store(disk.restarted())
            for (p in StreamingProvider.entries) {
                val state = tokens.stateOf(p)
                // 1
                check(state.isConsistent()) { "inconsistent ${p.name} state $state" }
                if (!unreadable || "provider_state_${p.name}" !in disk.unreadable) {
                    if (p in mayHaveLostAccount) {
                        check(state.active == null || state.active == latest[p]) { "${p.name} account ${state.active}, newest ${latest[p]}" }
                    } else {
                        check(state.active == latest[p]) { "${p.name} account ${state.active}, newest ${latest[p]}" }
                    }
                }
                // 2
                check(tokens.getAccount(p) == state.account) { "${p.name} published account differs from its state" }
                if (!unreadable) {
                    check(tokens.pendingRemovalsOf(p).map { it.signInId } == state.pendingRemovals.map { it.signInId }) {
                        "${p.name} published pending removals differ from its state"
                    }
                }
                check(tokens.pendingRemovalsOf(p).none { it.signInId == state.active }) { "${p.name} account listed as pending" }
                // 5
                check(state.switch == null || state.switch.signInId == state.active) { "${p.name} switch bound to ${state.switch}" }
            }
            // 3
            for ((id, p) in everStored) {
                check(id in removed || readable.stateOf(p).record(id) != null || tokens.stateOf(p).record(id) != null) {
                    "sign-in $id of ${p.name} was dropped"
                }
            }
            if (!tokens.hasUncertainState) {
                for (p in StreamingProvider.entries) {
                    readable.stateOf(p).signIns.forEach { everStored[it.signInId] = p }
                }
                // 6
                if (!unreadable) {
                    for (p in StreamingProvider.entries) {
                        check(readable.stateOf(p) == tokens.stateOf(p)) { "${p.name} restarts as ${readable.stateOf(p)}, was ${tokens.stateOf(p)}" }
                    }
                }
            }
        }
    }

    private fun TestScope.store(disk: FakeTokenStorage) =
        TokenManager(disk, StandardTestDispatcher(testScheduler), SilentTokenLog)

    private companion object {
        const val SEEDS = 400
        const val STEPS = 80
        val REGRESSION_SEEDS = longArrayOf()
    }
}
