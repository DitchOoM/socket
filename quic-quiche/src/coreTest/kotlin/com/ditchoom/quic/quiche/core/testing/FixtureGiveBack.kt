@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.testing

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update

/**
 * Where a fixture that borrows pooled runs for the length of a test says how it gives them back. A rig that builds connections
 * (a server rig, say) owns what they hold, and tests that use it should not each remember to end them: the rig registers its
 * give-back here when it is made, and the JVM test run ([com.ditchoom.quic.quiche.core.testing.PoolOutListener]) runs what is
 * registered after each test. A test that wants its fixture's memory returned earlier ends the fixture itself.
 */
internal object FixtureGiveBack {
    private val registered = AtomicReference<List<() -> Unit>>(emptyList())

    fun register(giveBack: () -> Unit) {
        registered.update { it + giveBack }
    }

    /** Runs and forgets everything registered since the last call; a failing give-back does not stop the others. */
    fun runAll() {
        val now = registered.exchange(emptyList())
        for (giveBack in now) runCatching(giveBack)
    }
}
