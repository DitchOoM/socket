@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.testkit.app

import com.ditchoom.address.Dial
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Transport
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * One replay of a recorded app: the test's scope (virtual time: `advanceTimeBy`, `launch`, `backgroundScope`), the [net] the app's
 * connections run on, and the [ledger] its peers tell their calls to. The app's own code gets its [transport] and [config] from here;
 * nothing else about it changes.
 *
 * ```
 * @Test fun buyingShowsTheNewOrder() = appReplayTest(OrdersFile, HttpPeer.Default) {
 *     val screen = OrdersScreen(shopApi(::transport))
 *     screen.open(page = 1)
 *     assertEquals("24 orders", screen.title)
 * }
 * ```
 */
@OptIn(ExperimentalAtomicApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AppReplay internal constructor(
    private val test: TestScope,
    /** The test's network: the monitor, `offline()`, `path(...)` and the faults of the app's bad-condition tests. */
    val net: FakeNetwork,
    /** When the recording began, as its file says. */
    val began: Began,
) : AppRun,
    CoroutineScope by test {
    /** The test's scheduler: `testScheduler.advanceTimeBy(...)` moves the virtual time the app runs on. */
    val testScheduler: TestCoroutineScheduler get() = test.testScheduler

    /**
     * The scope of what outlives the body: peers and the network run in it, and so does what the app opens. [replayApp] cancels it
     * when the body is over and lets the app's connections end before it returns ([letTheAppEnd]).
     */
    override val backgroundScope: CoroutineScope =
        CoroutineScope(test.backgroundScope.coroutineContext + SupervisorJob(test.backgroundScope.coroutineContext[Job]))

    /** Moves virtual time on by [time], running what falls due. */
    fun advanceTimeBy(time: Duration) = test.testScheduler.advanceTimeBy(time)

    /** Virtual time now, in milliseconds. */
    val currentTime: Long get() = test.testScheduler.currentTime

    private val running = AtomicReference<Running>(Running.Nobody)

    /** What the peers answered and what the app asked that the recording does not hold. */
    val ledger: CallLedger = CallLedger { cut(it) }

    /** The recorded calls and what became of them. */
    val calls: AppCalls get() = ledger.calls()

    /** The configuration the app's connections take: the network's clocks and dispatcher, so its deadlines and pumps follow the test's virtual time. */
    internal val ending = OwnersEnding()

    override val config: TransportConfig get() = net.config().endingTold(ending)

    override val capture: Capture get() = Capture.Off

    /**
     * A transport to [to] on the test's network: what the app's client is built on. TLS is accepted and not simulated, so the bytes the
     * peer reads are plaintext.
     */
    override fun transport(
        to: Dial,
        tls: ClientTls,
        options: TcpOptions,
    ): Transport = net.transport(to, tls, options = options, config = config)

    /** Fails the test unless the app made every call the recording holds (answer 3: the calls never made are only listed by default). */
    fun assertAllCallsMade() {
        val unmade = ledger.notYetAsked()
        if (unmade.isNotEmpty()) throw AppReplayFailed(listOf(AppProblem.CallsNotMade(unmade)))
    }

    internal fun runs(job: Job) = running.store(Running.Is(job))

    private fun cut(problem: AppProblem.UnknownCall) {
        // The test fails at once: the app's own code is stopped where it asked, whatever it does with the answer it got.
        when (val now = running.load()) {
            Running.Nobody -> Unit
            is Running.Is -> now.job.cancel(CancellationException(problem.describe()))
        }
    }

    private sealed interface Running {
        object Nobody : Running

        class Is(
            val job: Job,
        ) : Running
    }
}
