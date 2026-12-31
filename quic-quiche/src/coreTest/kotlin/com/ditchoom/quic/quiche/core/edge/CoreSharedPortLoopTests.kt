@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A lent channel's connection shares its loop with connections on sockets the loop owns. On the native stack an owned
 * socket keeps the loop's receive buffers armed in its receive records between reads, so a lent channel's io finds the
 * loop's pool empty and must take its buffer from an armed slot.
 */
class CoreSharedPortLoopTests {
    @Test
    fun aLentClientReceivesOnALoopWhoseOwnedSocketHoldsItsReceiveBuffers() =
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
            val loops = LoopSet(1, clock = realClock, stack = testNetStack)
            val shared =
                UdpSocket
                    .bind(
                        BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                        bufferFactory = leakedMemory(),
                    ).shareQuic(this)
            try {
                // An owned socket first: its reads arm the loop's receive buffers.
                val owned = connectCore(realClock, listener.port.number, loops = loops)
                assertSharedPortEchoes(owned.connection.public(), 0)
                val lent =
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
                assertSharedPortEchoes(lent.connection.public(), 1)
                assertSharedPortEchoes(owned.connection.public(), 2)
                lent.connection.closeNow(QuicError.NoError)
                owned.connection.closeNow(QuicError.NoError)
            } finally {
                loops.close()
                shared.close()
                handlers.cancel()
                listener.closeAll()
            }
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val WAIT = 10.seconds
    }
}
