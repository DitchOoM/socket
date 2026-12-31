@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.conn.moveWantedWork
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A move on a lent socket: the loop refuses it typed, since the caller's socket cannot be replaced, and the connection
 * stays on the socket it has, echoing; no second socket is opened beside it.
 */
class CoreSharedPortMoveTests {
    @Test
    fun aMoveOnALentSocketIsRefusedAndTheConnectionStaysOnIt() =
        recordedBlocking {
            val served =
                serveQuicOnCore(
                    BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                    platformTlsConfig(),
                    coreTestOptions.forServer(),
                    memory = leakedMemory(),
                )
            val listener = assertIs<QuicServe.Serving<QuicListener<QuicConnection>>>(served).value
            val handlers = launch { listener.serve { acceptEachStream(::sharedPortEcho) } }
            val shared =
                UdpSocket
                    .bind(
                        BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                        bufferFactory = leakedMemory(),
                    ).shareQuic(this)
            val loops = LoopSet(1, clock = realClock, stack = testNetStack)
            try {
                val client =
                    coreConnect(
                        host = Host(LOOPBACK),
                        port = listener.port.number,
                        identity = Host("localhost"),
                        options = coreTestOptions.withSessionStore(QuicSessionStore.NotKept),
                        factory = leakedMemory(),
                        api = platformQuicheApi(),
                        deadline = ConnectDeadline.after(WAIT, realClock.clocks),
                        readPolicy = Deadline.Within(WAIT),
                        writePolicy = Deadline.Within(WAIT),
                        loops = loops,
                        ride = ClientRide.Lent(lentChannelOf(shared.quic)),
                    )
                val connection = client.connection.public()
                assertSharedPortEchoes(connection, 0)
                client.conn.submit(moveWantedWork(MoveWanted(PeerKey.v4(0, ANOTHER_V4), RttPrior.CONFIGURED)))
                val marks = awaitMark(client, "LentRefused")
                assertTrue("Moved" !in marks && "OpenRefused" !in marks, "no second socket was asked for beside the lent one: $marks")
                assertSharedPortEchoes(connection, 1)
                client.connection.closeNow(QuicError.NoError)
                val began = TimeSource.Monotonic.markNow()
                while (client.loop.connections.value() != 0L && began.elapsedNow() < WAIT) delay(10.milliseconds)
                assertEquals(0L, client.loop.connections.value(), "the ended connection left its loop, and let go of its socket")
                assertTrue(shared.quic.isOpen, "the lent socket outlives the connection")
            } finally {
                loops.close()
                shared.close()
                handlers.cancel()
                listener.closeAll()
            }
        }

    /** The path marks of [client]'s flight once [mark] is among them, within [WAIT]. */
    private suspend fun awaitMark(
        client: CoreClient,
        mark: String,
    ): List<String> {
        val began = TimeSource.Monotonic.markNow()
        while (true) {
            val marks = ArrayList<String>()
            client.connection.dumpFlight(TraceSink { if (it is TraceEvent.PathState) marks += it.phase })
            if (mark in marks) return marks
            if (began.elapsedNow() > WAIT) throw AssertionError("no $mark within $WAIT: $marks")
            delay(20.milliseconds)
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"

        /** An address the lent socket is not on: a want for the one it carries on would be served as it is. */
        const val ANOTHER_V4 = 0x7F000002L
        val WAIT = 10.seconds
    }
}
