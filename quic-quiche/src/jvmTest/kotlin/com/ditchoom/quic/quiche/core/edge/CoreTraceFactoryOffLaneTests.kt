package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.trace.TraceSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A connect's trace factory is application code: it runs on the connect's own context, never on the setup lane every
 * connect in the process shares, so one that blocks delays only its own connect.
 */
class CoreTraceFactoryOffLaneTests {
    @Test
    fun aBlockingTraceFactoryOnOneConnectDelaysNoOtherConnect() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreTraceFactoryOffLaneTests::class) {
                withCoreEchoServer(realClock) { server ->
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val blocking =
                        coreTestOptions.withTrace(
                            Tracing.Captured(
                                QuicTraceCapture.perConnection({
                                    entered.countDown()
                                    release.await()
                                    TraceSink { }
                                }),
                            ),
                        )
                    val stuck =
                        async(Dispatchers.IO) {
                            // swallowed-cause-ok: it may end either way once released; what it opened is closed below
                            runCatching {
                                connectCore(
                                    realClock,
                                    server.port,
                                    options = blocking,
                                    timeout = 30.seconds,
                                    loops = realClock.loops,
                                )
                            }
                        }
                    try {
                        assertTrue(entered.await(10, TimeUnit.SECONDS), "the blocking factory was asked")
                        val other = runCatching { connectCore(realClock, server.port, timeout = 3.seconds, loops = realClock.loops) }
                        assertTrue(other.isSuccess, "another connect waited on the blocked factory: ${other.exceptionOrNull()}")
                        other.getOrThrow().connection.close(QuicError.NoError)
                    } finally {
                        release.countDown()
                        stuck.await().onSuccess { it.connection.close(QuicError.NoError) }
                    }
                }
            }
        }
}
