package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.Tracing
import com.ditchoom.socket.quic.core.demux.withCoreEchoServer
import com.ditchoom.socket.quic.trace.QuicTraceCapture
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.socket.trace.TraceSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A connect's trace factory is application code: it runs on the connect's own context, never on the setup lane every
 * connect in the process shares, so one that blocks delays only its own connect.
 */
class CoreTraceFactoryOffLaneTests {
    @Test
    fun aBlockingTraceFactoryOnOneConnectDelaysNoOtherConnect() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreTraceFactoryOffLaneTests::class) {
                withCoreEchoServer { server ->
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val blocking =
                        coreTestOptions.copy(
                            trace =
                                Tracing.Captured(
                                    QuicTraceCapture(sinkFor = {
                                        entered.countDown()
                                        release.await()
                                        TraceSink { }
                                    }),
                                ),
                        )
                    val stuck = async(Dispatchers.IO) { runCatching { connectCore(server.port, options = blocking, timeout = 30.seconds) } }
                    try {
                        assertTrue(entered.await(10, TimeUnit.SECONDS), "the blocking factory was asked")
                        val other = runCatching { connectCore(server.port, timeout = 3.seconds) }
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
