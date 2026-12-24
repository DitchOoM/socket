package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A connect cancelled at any instant unwinds promptly, whatever the socket and the loop were doing when the cancel landed:
 * toward a peer that never answers, where cancellation is the only end, and toward a server that answers, where the
 * handshake may complete first. Where datagrams ride Network.framework the cancel can land in its connect.
 */
class CoreCancelledHandshakeUnwindTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /** Connects to [port], cancels after the jitter, and answers whether the connect unwound within [UNWIND]. */
    private suspend fun cancelledAfter(
        port: Int,
        yields: Int,
        micros: Long,
    ): Boolean {
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val work =
            scope.async {
                val client = connectCore(realClock, port, loops = loops)
                client.connection.close(QuicError.NoError)
            }
        repeat(yields) { yield() }
        if (micros > 0) delay(micros.microseconds)
        work.cancel()
        return withTimeoutOrNull(UNWIND) { work.join() } != null
    }

    @Test
    fun aConnectToAPeerThatNeverAnswersUnwindsWhenCancelledAtAnyInstant() =
        recordedBlocking {
            val silent = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            try {
                val random = Random(7)
                val hung =
                    (0 until ITERATIONS).count {
                        !cancelledAfter(silent.localAddress.port.number, random.nextInt(0, 300), random.nextLong(0, 15_000))
                    }
                assertEquals(0, hung, "cancelled connects that did not unwind within $UNWIND, of $ITERATIONS")
            } finally {
                silent.close()
            }
        }

    @Test
    fun aConnectToAServerCancelledAtAnyInstantUnwindsAndTheServerServesTheNext() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val random = Random(11)
                val hung =
                    (0 until ITERATIONS).count {
                        !cancelledAfter(server.port, random.nextInt(0, 300), random.nextLong(0, 15_000))
                    }
                assertEquals(0, hung, "cancelled connects that did not unwind within $UNWIND, of $ITERATIONS")
                val client = connectCore(realClock, server.port, loops = loops)
                try {
                    val payload = Random(1).nextBytes(512)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    private companion object {
        const val ITERATIONS = 60
        val UNWIND = 5.seconds
    }
}
