@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import com.ditchoom.sansio.call.RetryBudgetSpent
import com.ditchoom.sansio.call.RetryPolicy
import com.ditchoom.sansio.call.retry
import com.ditchoom.transport.ConnectFailed
import com.ditchoom.transport.Intercepted
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TlsIdentityFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import com.ditchoom.transport.sansio.Frames
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * `TransportConfig.withInterceptor` on a TCP dial: the interceptor wraps the dial, once per dial and never per read or
 * write; what it answers is the dial's answer; what it repeats shows in the observer's connect facts.
 */
class DialInterceptorTests {
    private fun tcp() = tcpAvailable()

    /** Counts what runs through it and keeps what it saw. */
    private class Probe : Interceptor {
        var calls = 0
        var runs = 0
        val seen = ArrayList<String>()
        val answers = ArrayList<String>()

        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> {
            calls++
            seen += call.toString()
            runs++
            val result = attempt.run()
            answers += result.fold({ "ok" }, { it.toString() })
            return result
        }
    }

    /** Answers a failure of its own and never runs the rest. */
    private object Breaker : Interceptor {
        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> = CallResult.failed(Busy(BusyKind.Queue))
    }

    private class Told {
        val facts = Channel<Observed>(Channel.UNLIMITED)
        val observer = Observer { facts.trySend(it) }
    }

    private val quick =
        RetryPolicy.Default
            .withAttempts(3)
            .withBackoff(1.milliseconds, 2.milliseconds)
            .withJitter(0.0)

    @Test
    fun aSuccessfulDialPassesThroughTheInterceptorOnceAndTheConnectionWorks() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val probe = Probe()
            val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
            try {
                coroutineScope {
                    val serving =
                        launch {
                            server.serve {
                                val hello = BufferFactory.Default.allocate(5.bytes)
                                hello.writeText("hello")
                                hello.resetForRead()
                                write(hello).orReturn { fail("not sent: $it") }
                            }
                        }
                    val end =
                        connectTcp(
                            Dial(LOOPBACK_V4, server.port),
                            ClientTls.Plaintext,
                            config = TransportConfig.Default.leaked().withInterceptor(probe),
                        ) {
                            readEach { }
                        }.orReturn { fail("not connected: $it") }
                    assertSame(End.PeerFinished, end)
                    serving.cancelAndJoin()
                }
            } finally {
                server.stopAccepting()
            }
            assertEquals(1, probe.calls, "one dial, one run: not one per read")
            assertTrue(probe.seen.single().startsWith("Dial(dial $LOOPBACK_V4:"), "was ${probe.seen}")
            assertEquals(listOf("ok"), probe.answers)
        }

    @Test
    fun aTlsDialPassesThroughTheInterceptorOnceHandshakeIncluded() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val probe = Probe()
            val server =
                TcpListener.bindLoopback(0, TransportConfig.Default.leaked(), tls = testServerTls()).fold({ it }, { why ->
                    if ((why as? NotBound.BadSetup.TlsSetup)?.fault ==
                        TransportFailure.Tls.IdentityUnusable(TlsIdentityFault.ServerTlsUnsupported)
                    ) {
                        return@runTestNoTimeSkipping
                    }
                    fail("not bound: $why")
                })
            try {
                coroutineScope {
                    val serving = launch { server.serve { readString(deadline = 5.seconds) } }
                    connectTcp(
                        Dial(LOOPBACK_V4, server.port),
                        TlsConfig.Insecure,
                        config =
                            TransportConfig.Default
                                .leaked()
                                .withInterceptor(probe),
                    ) {
                        write { writeText("hello") }.orThrow()
                    }.orReturn { fail("not connected: $it") }
                    serving.cancelAndJoin()
                }
            } finally {
                server.stopAccepting()
            }
            assertEquals(1, probe.calls, "one dial, handshake included")
            assertEquals(listOf("ok"), probe.answers)
        }

    @Test
    fun retryRepeatsARefusedDialAndEachAttemptTellsItsOwnConnectFailure() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val inner = Probe()
            val told = Told()
            val config =
                TransportConfig.Default
                    .leaked()
                    .withConnectTimeout(2.seconds)
                    .observe(AllLayers.Info, told.observer)
                    .withInterceptor(inner)
                    .withInterceptor(retry(quick, MonotonicClock))
            val why =
                TcpConnection
                    .connect(Dial(LOOPBACK_V4, REFUSED_PORT), ClientTls.Plaintext, config = config)
                    .fold({ fail("connected to the refused port") }, { it })
            assertIs<NotOpened.TurnedAway.PortClosed>(why, "was $why")
            assertEquals(3, inner.runs, "retry made three attempts in all")
            repeat(3) { withTimeout(10.seconds) { while (told.facts.receive() !is ConnectFailed) Unit } }
        }

    @Test
    fun theLastAttemptsFailureIsTheAnswerAsItWasNotReworded() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val plain =
                TcpConnection.connect(
                    Dial(LOOPBACK_V4, REFUSED_PORT),
                    ClientTls.Plaintext,
                    config = TransportConfig.Default.leaked().withConnectTimeout(2.seconds),
                )
            val retried =
                TcpConnection.connect(
                    Dial(LOOPBACK_V4, REFUSED_PORT),
                    ClientTls.Plaintext,
                    config =
                        TransportConfig.Default
                            .leaked()
                            .withConnectTimeout(2.seconds)
                            .withInterceptor(retry(quick, MonotonicClock)),
                )
            assertEquals(plain.fold({ fail("connected") }, { it }), retried.fold({ fail("connected") }, { it }))
        }

    @Test
    fun anInterceptorThatAnswersAFailureOfItsOwnDialsNothingAndTellsNoConnectFact() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val told = Told()
            val config =
                TransportConfig.Default
                    .leaked()
                    .observe(AllLayers.Info, told.observer)
                    .withInterceptor(Breaker)
            val why =
                TcpConnection
                    .connect(
                        Dial(LOOPBACK_V4, REFUSED_PORT),
                        ClientTls.Plaintext,
                        config = config,
                    ).fold({ fail("connected") }, { it })
            assertEquals(BusyKind.Queue, assertIs<Busy>(assertIs<Intercepted>(why).why).what)
            assertEquals(null, withTimeoutOrNull(200.milliseconds) { told.facts.receive() }, "nothing was dialled, so nothing is told")
        }

    @Test
    fun theRetryBudgetBoundsRepeatedDialsAndItsFailureIsTheAnswer() =
        runTestNoTimeSkipping {
            if (!tcp()) return@runTestNoTimeSkipping
            val noBudget = quick.withBudget(quick.budget.withPercent(0).withMinimum(0))
            val config =
                TransportConfig.Default
                    .leaked()
                    .withConnectTimeout(2.seconds)
                    .withInterceptor(retry(noBudget, MonotonicClock))
            val why =
                TcpConnection
                    .connect(
                        Dial(LOOPBACK_V4, REFUSED_PORT),
                        ClientTls.Plaintext,
                        config = config,
                    ).fold({ fail("connected") }, { it })
            assertSame(RetryBudgetSpent, assertIs<Intercepted>(why).why)
        }

    @Test
    fun interceptorsRunOutermostFirstAndEachWithInterceptorGoesOutside() {
        val a = Probe()
        val b = Probe()
        val config = TransportConfig.Default.withInterceptor(a).withInterceptor(b)
        assertEquals(listOf<Interceptor>(b, a), config.interceptors)
        assertNotEquals(TransportConfig.Default, TransportConfig.Default.withInterceptor(a))
        assertEquals(TransportConfig.Default.withInterceptor(a), TransportConfig.Default.withInterceptor(a))
        assertTrue(TransportConfig.Default.interceptors.isEmpty(), "no interceptor by default")
    }

    @Test
    fun aSessionsDialIsWrappedToo() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcp()) return@runTestNoTimeSkipping
            val inner = Probe()
            val frames = Frames()
            var ends = 0
            val plan = ReconnectDecide { _, _, now -> if (++ends < 2) ReconnectDecision.retryAt(now) else ReconnectDecision.GiveUp }
            val session = Session(frames, Limits.Default, Reconnect.with(plan))
            val config =
                TransportConfig.Default
                    .leaked()
                    .withConnectTimeout(2.seconds)
                    .withInterceptor(inner)
                    .withInterceptor(retry(quick.withBudget(quick.budget.withMinimum(10)), MonotonicClock))
            val closed = session.runOn(TcpConnection.transport(Dial(LOOPBACK_V4, REFUSED_PORT), ClientTls.Plaintext, config = config))
            assertIs<NotOpened.TurnedAway.PortClosed>(closed.last, "was ${closed.last}")
            assertEquals(6, inner.runs, "two session dials, each retried to three attempts")
        }
}
