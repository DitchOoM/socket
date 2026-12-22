package com.ditchoom.testsuite.quic

import com.ditchoom.address.Dial
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.quiche.Quiche
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Cancels [connectQuic], the public client connect, at every suspension point on its way, in a forced order.
 *
 * The connect runs on a [CancelAtResume] dispatcher: every resumption of the connect coroutine goes through it, and the
 * Nth one cancels the connect's job first and then lets that resumption run, so the coroutine wakes from its Nth suspension
 * (or at its start, for N = 1) already cancelled. N counts up from 1 until a connect completes without being cancelled, so
 * every suspension point of the chain (before the socket opens, the setup lane's hand-back, the handshake's waits, the
 * return of the connect, the block, the close that follows it) is cancelled exactly once, whatever the timing of the peer.
 * After every cancel the connect ends cancelled (or was already through, and its block ran and closed), and at the end no
 * descriptor opened by the sweep is left, a fresh connect still works and the listener still closes.
 *
 * Meant for Kotlin/Native debug: a local that is reassigned after a suspension and read in a `finally` when a later suspension
 * is cancelled (`var setup` in the client connect) must read the object it was last set to.
 */
abstract class QuicConnectCancelTestSuite {
    abstract fun testTlsConfig(): QuicTlsConfig

    /** Platform hook for skip-on-missing-native-lib semantics. */
    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    /** Whether [openDescriptors] answers; where it does not, only the behaviour is checked. */
    protected open fun listsDescriptors(): Boolean = false

    /** The descriptors open in this process now; asked only where [listsDescriptors]. */
    protected open fun openDescriptors(): Set<Int> = emptySet()

    private val options =
        QuicOptions.Default
            .withPeerVerification(PeerVerification.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    /** What one attempt saw of the connect. */
    private enum class End { Cancelled, Completed }

    private enum class Reached { NotStarted, InConnect, InBlock, BlockDone }

    @OptIn(ExperimentalAtomicApi::class)
    private class CancelAtResume(
        private val target: Int,
    ) : CoroutineDispatcher() {
        val resumes = AtomicInt(0)
        lateinit var job: Job

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (resumes.incrementAndFetch() == target) job.cancel()
            Dispatchers.Default.dispatch(context, block)
        }
    }

    @Test
    fun cancelAtEverySuspensionPointOfTheConnect() =
        runQuicTest(timeout = 120.seconds) {
            wrapTestBody {
                withListener(testTlsConfig(), options) { listener ->
                    val serving = launch { listener.serve { } }
                    try {
                        val port = listener.port.number
                        // One whole connect first: the loops and pools it creates are the process's, not the sweep's.
                        assertEquals(Reached.BlockDone, attempt(port, Int.MAX_VALUE).reached)
                        val before = if (listsDescriptors()) openDescriptors() else null
                        val atPoint = HashMap<Reached, Int>()
                        var points = 0
                        var n = 1
                        while (true) {
                            val a = attempt(port, n)
                            atPoint[a.reached] = (atPoint[a.reached] ?: 0) + 1
                            if (a.reached == Reached.BlockDone && a.end == End.Completed) {
                                points = a.resumes
                                break
                            }
                            assertTrue(
                                a.end == End.Cancelled || a.reached == Reached.BlockDone,
                                "attempt $n: neither cancelled nor completed: $a",
                            )
                            n++
                            assertTrue(n < 2000, "the connect never completed uncancelled")
                        }
                        println("CONNECT-CANCEL points=$points reached=$atPoint")
                        assertTrue(points >= 3, "only $points resumptions on the way: the sweep did not cover the chain")
                        assertTrue((atPoint[Reached.NotStarted] ?: 0) >= 1, "no cancel before the connect started: $atPoint")
                        assertTrue((atPoint[Reached.InConnect] ?: 0) >= 1, "no cancel inside the connect: $atPoint")
                        if (before != null) {
                            var left: Set<Int> = emptySet()
                            val settled =
                                withTimeoutOrFalse(10.seconds) {
                                    while (true) {
                                        left = openDescriptors() - before
                                        if (left.isEmpty()) return@withTimeoutOrFalse
                                        delay(50)
                                    }
                                }
                            assertTrue(settled || left.isEmpty(), "descriptors left open by cancelled connects: $left")
                        }
                        // The listener and the engine are still sound.
                        assertEquals(Reached.BlockDone, attempt(port, Int.MAX_VALUE).reached)
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /**
     * Cancelled in the handshake and after it, forced by the peer: a connect to a port nothing serves is cancelled while it
     * waits (it has no answer to come), and a connect that did handshake is cancelled while its block waits, the connection up.
     */
    @Test
    fun cancelWhileTheHandshakeWaitsAndWhileTheConnectionIsUp() =
        runQuicTest(timeout = 60.seconds) {
            wrapTestBody {
                val unserved = withListener(testTlsConfig(), options) { it.port.number } // closed on return: nothing answers there
                repeat(3) {
                    val job =
                        launch(Dispatchers.Default) {
                            connectQuic(Quiche, Dial("127.0.0.1", unserved), TEST_ALPN, options, within(30.seconds)) { }
                        }
                    delay(250)
                    job.cancel()
                    assertNotNull(withTimeoutOrNull(10.seconds.scaled) { job.join() }, "timed out")
                    assertTrue(job.isCancelled || job.isCompleted, "the connect to nothing did not end after its cancel")
                }
                withListener(testTlsConfig(), options) { listener ->
                    val serving = launch { listener.serve { } }
                    try {
                        repeat(5) {
                            val up = kotlinx.coroutines.CompletableDeferred<Unit>()
                            val job =
                                launch(Dispatchers.Default) {
                                    connectQuic(Quiche, Dial("127.0.0.1", listener.port.number), TEST_ALPN, options, within(10.seconds)) {
                                        up.complete(Unit)
                                        kotlinx.coroutines.awaitCancellation()
                                    }
                                }
                            assertNotNull(withTimeoutOrNull(10.seconds.scaled) { up.await() }, "timed out")
                            job.cancel()
                            assertNotNull(withTimeoutOrNull(10.seconds.scaled) { job.join() }, "timed out")
                            assertTrue(job.isCancelled, "a connect cancelled in its block did not end cancelled")
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    private class Attempt(
        val reached: Reached,
        val end: End,
        val resumes: Int,
    ) {
        override fun toString() = "Attempt(reached=$reached, end=$end, resumes=$resumes)"
    }

    @OptIn(ExperimentalAtomicApi::class)
    private suspend fun attempt(
        port: Int,
        cancelAt: Int,
    ): Attempt {
        val dispatcher = CancelAtResume(cancelAt)
        var reached = Reached.NotStarted
        val job =
            kotlinx.coroutines.CoroutineScope(dispatcher).launch(start = CoroutineStart.LAZY) {
                reached = Reached.InConnect
                connectQuic(Quiche, Dial("127.0.0.1", port), TEST_ALPN, options, within(10.seconds)) {
                    reached = Reached.InBlock
                }
                reached = Reached.BlockDone
            }
        dispatcher.job = job
        job.start()
        assertNotNull(withTimeoutOrNull(20.seconds.scaled) { job.join() }, "timed out")
        return Attempt(reached, if (job.isCancelled) End.Cancelled else End.Completed, dispatcher.resumes.load())
    }

    private suspend fun withTimeoutOrFalse(
        timeout: kotlin.time.Duration,
        block: suspend () -> Unit,
    ): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(timeout) {
            block()
            true
        } ?: false
}
