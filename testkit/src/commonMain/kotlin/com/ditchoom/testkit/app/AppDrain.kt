@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.testkit.app

import com.ditchoom.sansio.Observer
import com.ditchoom.transport.ScopeShutdownAsked
import com.ditchoom.transport.ScopeShutdownEnded
import com.ditchoom.transport.Scopes
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.concurrent.atomics.AtomicInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The owners the app made on its configuration did not report their end, on the test's virtual time, within [waited] after the helper
 * cancelled the app's scope. A scope that ends ends its owner gracefully, and that work runs on the test's scheduler; [stillEnding]
 * owners had begun and had not finished.
 */
class AppDidNotEnd(
    val stillEnding: Int,
    val waited: Duration,
) : IllegalStateException(
        "the app's connections did not end within $waited of virtual time after its scope was cancelled: " +
            "$stillEnding owners began to end and never reported it",
    )

/** Counts the owners that began to end and the owners that finished, as the facts of the app's configuration tell them. */
internal class OwnersEnding : Observer {
    private val asked = AtomicInt(0)
    private val ended = AtomicInt(0)

    override fun seen(event: com.ditchoom.sansio.Observed) {
        when (event) {
            is ScopeShutdownAsked -> asked.incrementAndFetch()
            is ScopeShutdownEnded -> ended.incrementAndFetch()
            else -> Unit
        }
    }

    /** Owners that began to end and have not finished. */
    val pending: Int get() = asked.load() - ended.load()
}

/** This configuration telling [ending] when the owners made with it begin and finish ending. */
internal fun TransportConfig.endingTold(ending: OwnersEnding): TransportConfig = observe(Scopes.Info, ending)

/**
 * Lets what a cancelled app scope started run to its end: the graceful ending of its owners runs on this test's scheduler, so it
 * only happens while the scheduler is stepped. A helper that cancels an app's scope itself ([recordAppOn], [replayApp]) calls this
 * before it returns, so every buffer the app's connections held is back (wasm linear memory is never collected, and `runTest` steps
 * nothing once its body is over). Steps virtual time in small pieces until no owner that began to end is still ending, for at most
 * [limit]; then [AppDidNotEnd].
 */
internal suspend fun TestScope.letTheAppEnd(
    ending: OwnersEnding,
    limit: Duration = 30.seconds,
) {
    val step = 50.milliseconds
    var waited = Duration.ZERO
    runCurrent()
    while (ending.pending > 0 && waited < limit) {
        advanceTimeBy(step)
        runCurrent()
        waited += step
    }
    if (ending.pending > 0) throw AppDidNotEnd(ending.pending, waited)
}
