@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.Clocks
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A connection of the epoll engine ended before each step of its opener, one run for each, over TLS: an open that returns hands over an open
 * connection, and any other fails.
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class)
class LinuxClosedAsItOpensTests {
    /** Runs what it is given in order, and [before] ahead of the step number [at]. */
    private class Stepping(
        private val at: Int,
        private val before: () -> Unit,
    ) : CoroutineDispatcher() {
        private val lane = Dispatchers.Default.limitedParallelism(1)
        val steps = AtomicInt(0)

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = lane.dispatch(
            context,
            Runnable {
                if (steps.fetchAndIncrement() == at) before()
                block.run()
            },
        )
    }

    /** What an open came to, and whether its connection was open then. */
    private class Opening(
        val result: Result<Unit>,
        val openAtReturn: Boolean,
    )

    @Test
    fun anOpenThatReturnsHandsOverAnOpenConnection() =
        atEveryStep(before = { client, _ -> client.abort() }) { client, opening, step ->
            if (opening.result.isSuccess) {
                assertTrue(opening.openAtReturn, "ended before $step, and the open returned")
            } else {
                assertIs<TransportException>(opening.result.exceptionOrNull())
            }
            client.abort()
        }

    /** The opener's caller is cancelled: a socket the dial had won by then is closed, as nobody else has it. */
    @Test
    fun anOpenWhoseCallerIsCancelledLeavesNoSocketOpen() =
        atEveryStep(before = { _, opener -> opener.cancel() }) { client, opening, step ->
            if (opening.result.isSuccess) {
                client.abort()
            } else {
                assertIs<CancellationException>(opening.result.exceptionOrNull())
                assertFalse(client.isOpen, "cancelled before $step, and its socket is open")
            }
        }

    /** A clock that stands still and runs [before] as the [at]th bound of the opener is met: what the bound was for is done, and the opener goes on. */
    private class BoundsMet(
        private val at: Int,
        private val still: Clock = HandClock(),
        private val before: () -> Unit,
    ) : Clock by still {
        val met = AtomicInt(0)

        override fun wakeAt(
            time: Nanos,
            on: CoroutineContext,
            wake: LaneWake,
        ): OneShot {
            val timer = still.wakeAt(time, on, wake)
            return object : OneShot {
                override fun cancel() {
                    timer.cancel()
                    if (met.fetchAndIncrement() == at) before()
                }
            }
        }
    }

    /** Ended when the connect is over, and when the handshake is: no wait comes after either, so only the opener's own last step can see it. */
    @Test
    fun aConnectionEndedAsItsHandshakeIsOverIsNotHandedOver() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            withTlsServer(LinuxClosedAsItOpensTests::class) { port ->
                for (at in 0..1) {
                    lateinit var client: TcpClientConnection
                    val clock = BoundsMet(at) { client.abort() }
                    val clocks = Clocks(clock, TestCoroutineScheduler().virtualClocks().wall)
                    val transport = TransportConfig.Default.leaked().withClocks(clocks)
                    client = LinuxEngine.Epoll.client(TcpConfig.client(transport, tls = TlsConfig.Insecure))
                    assertFailsWith<TransportException>("ended at bound $at") { client.open(Dial("127.0.0.1", port)) }
                    assertTrue(clock.met.load() > at, "the opener met no bound $at")
                }
            }
        }

    /**
     * The opener's caller is cancelled when the connect is over, and when the handshake is, with no step of the dispatcher after it: the open
     * fails, and nobody but the open has the socket.
     */
    @Test
    fun aCallerCancelledAsItsHandshakeIsOverLeavesNoSocketOpen() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            withTlsServer(LinuxClosedAsItOpensTests::class) { port ->
                for (at in 0..1) {
                    val opener = Job()
                    val clock = BoundsMet(at) { opener.cancel() }
                    val clocks = Clocks(clock, TestCoroutineScheduler().virtualClocks().wall)
                    val transport = TransportConfig.Default.leaked().withClocks(clocks)
                    val client = LinuxEngine.Epoll.client(TcpConfig.client(transport, tls = TlsConfig.Insecure))
                    val answer = CompletableDeferred<Result<Unit>>()
                    CoroutineScope(Dispatchers.Default + opener).launch(start = CoroutineStart.ATOMIC) {
                        answer.complete(runCatching { client.open(Dial("127.0.0.1", port)) })
                    }
                    assertIs<CancellationException>(answer.await().exceptionOrNull(), "cancelled at bound $at")
                    val leftOpen = client.isOpen
                    client.abort()
                    assertFalse(leftOpen, "cancelled at bound $at, and its socket is open")
                }
            }
        }

    private fun atEveryStep(
        before: (client: TcpClientConnection, opener: Job) -> Unit,
        look: suspend (client: TcpClientConnection, opening: Opening, step: String) -> Unit,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) {
        withTlsServer(LinuxClosedAsItOpensTests::class) { port ->
            var at = 0
            var ended = 0
            while (true) {
                val client = LinuxEngine.Epoll.client(TcpConfig.client(TransportConfig.Default.leaked(), tls = TlsConfig.Insecure))
                val opener = Job()
                val stepping = Stepping(at) { before(client, opener) }
                val answer = CompletableDeferred<Opening>()
                CoroutineScope(stepping + opener).launch(start = CoroutineStart.ATOMIC) {
                    val opened = runCatching { client.open(Dial("127.0.0.1", port)) }
                    answer.complete(Opening(opened, client.isOpen))
                }
                val opening = answer.await()
                if (opening.result.isFailure) ended++
                look(client, opening, "step $at of ${stepping.steps.load()}")
                // No step was left to end it before.
                if (stepping.steps.load() <= at) break
                at++
            }
            assertTrue(ended > 0, "no open was ended")
        }
    }
}
