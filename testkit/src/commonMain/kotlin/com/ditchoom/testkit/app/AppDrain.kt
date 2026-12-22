@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.testkit.app

import com.ditchoom.testkit.net.FakeNetwork
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The connections of an app's scope did not end, on the test's virtual time, within [waited] after the helper cancelled the scope.
 * A scope that ends ends its owner gracefully, and that work runs on the test's scheduler; [openLinks] are still up on the network.
 */
class AppDidNotEnd(
    val openLinks: Int,
    val waited: Duration,
) : IllegalStateException(
        "the app's connections did not end within $waited of virtual time after its scope was cancelled: $openLinks links of the network are still up",
    )

/**
 * Lets what a cancelled app scope started run to its end: the graceful ending of its owners runs on this test's scheduler, so it
 * only happens while the scheduler is stepped. A helper that cancels an app's scope itself ([recordAppOn], [replayApp]) calls this
 * before it returns, so every buffer the app's connections held is back (a wasm linear memory never takes it back by itself, and
 * `runTest` steps nothing once its body is over). Steps virtual time in small pieces until [net] holds no live link, for at most
 * [limit]; then [AppDidNotEnd].
 */
internal suspend fun TestScope.letTheAppEnd(
    net: FakeNetwork,
    limit: Duration = 30.seconds,
) {
    val step = 50.milliseconds
    var waited = Duration.ZERO
    runCurrent()
    while (net.liveLinks > 0 && waited < limit) {
        advanceTimeBy(step)
        runCurrent()
        waited += step
    }
    if (net.liveLinks > 0) throw AppDidNotEnd(net.liveLinks, waited)
}
