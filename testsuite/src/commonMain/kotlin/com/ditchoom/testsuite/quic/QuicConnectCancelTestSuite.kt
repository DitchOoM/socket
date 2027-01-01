package com.ditchoom.testsuite.quic

import com.ditchoom.address.Dial
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.transport.tls.CertificateCheck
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

    /** The sockets among [descriptors], where the platform can tell a socket from a poller; none where it cannot. */
    protected open fun socketsAmong(descriptors: Set<Int>): Set<Int> = emptySet()

    /** The descriptors open in this process now; asked only where [listsDescriptors]. */
    protected open fun openDescriptors(): Set<Int> = emptySet()

    private val options =
        QuicClientOptions.Default
            .withCertificateCheck(CertificateCheck.Skipped)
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
                        val baseline = if (listsDescriptors()) settledDescriptors() else emptySet()
                        // Any sweep may start the last loop of the process's shared client loop set (two, kept for the process), when
                        // the first is busy at that moment: that adds one poller, never a socket, and only once. A leak is a socket,
                        // or a descriptor per cancelled connect, which grows with every sweep.
                        val first = sweep(port)
                        println("CONNECT-CANCEL points=${first.points} reached=${first.atPoint}")
                        assertTrue(first.points >= 3, "only ${first.points} resumptions on the way: the sweep did not cover the chain")
                        assertTrue((first.atPoint[Reached.NotStarted] ?: 0) >= 1, "no cancel before the connect started: ${first.atPoint}")
                        assertTrue((first.atPoint[Reached.InConnect] ?: 0) >= 1, "no cancel inside the connect: ${first.atPoint}")
                        val before = if (listsDescriptors()) settledDescriptors() else emptySet()
                        val grown = before - baseline
                        println("CONNECT-CANCEL descriptors the first sweep left: $grown, sockets among them: ${socketsAmong(grown)}")
                        // What the first sweep started is a loop's poller, never a socket of a connect it cancelled.
                        assertEquals(emptySet(), socketsAmong(grown), "sockets left open by cancelled connects")
                        repeat(2) { sweep(port) }
                        if (listsDescriptors()) {
                            val after = settledDescriptors()
                            val added = after - baseline
                            val sockets = socketsAmong(added)
                            val told = "all sweeps added $added, sockets among them: $sockets; the first alone added $grown"
                            assertEquals(emptySet(), sockets, "sockets left open by cancelled connects: $told")
                            assertTrue(added.size <= LATE_LOOPS, "more descriptors left open than a late loop's poller: $told")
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

    private companion object {
        /** The loops of the shared client set that the connect before the sweeps had not started yet: each adds one poller, once. */
        const val LATE_LOOPS = 1
    }

    private class Swept(
        val points: Int,
        val atPoint: Map<Reached, Int>,
    )

    /** Cancels the connect at resumption 1, 2, ... until one completes uncancelled. */
    private suspend fun sweep(port: Int): Swept {
        val atPoint = HashMap<Reached, Int>()
        var n = 1
        while (true) {
            val a = attempt(port, n)
            atPoint[a.reached] = (atPoint[a.reached] ?: 0) + 1
            if (a.reached == Reached.BlockDone && a.end == End.Completed) return Swept(a.resumes, atPoint)
            assertTrue(
                a.end == End.Cancelled || a.reached == Reached.BlockDone,
                "attempt $n: neither cancelled nor completed: $a",
            )
            n++
            assertTrue(n < 2000, "the connect never completed uncancelled")
        }
    }

    /** The open descriptors once they stopped changing for 300 ms (closes on the loops are asynchronous), within 10 s. */
    private suspend fun settledDescriptors(): Set<Int> {
        var last = openDescriptors()
        var stable = 0
        withTimeoutOrFalse(10.seconds) {
            while (stable < 6) {
                delay(50)
                val now = openDescriptors()
                if (now == last) stable++ else stable = 0
                last = now
            }
        }
        return last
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
