@file:OptIn(ExperimentalDatagramApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicSocketDrops
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.currentThreadName
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.currentThreadId
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.udp.AnyPeerDatagramChannel
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A connection's or a listener's close returns with its lent channel free again: a connect or serve right after it,
 * as an ICE restart or a retry makes one, succeeds with no wait of its own.
 */
class CoreLentReleaseTests {
    @Test
    fun aConnectRightAfterTheCloseOfTheLastOneOnTheSameChannelSucceeds() =
        recordedBlocking {
            val (listener, handlers) = echoingOwnedListener()
            val shared =
                UdpSocket
                    .bind(
                        BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral),
                        bufferFactory = leakedMemory(),
                    ).shareQuic(this)
            try {
                repeat(ROUNDS) { round ->
                    val connection = dial(shared.quic, listener.port.number)
                    assertSharedPortEchoes(connection, round)
                    assertIs<QuicSocketDrops.LentChannel>(assertIs<QuicStatsRead.Read>(connection.stats()).stats.socketDrops)
                    connection.close(Shutdown.Immediate)
                }
            } finally {
                handlers.cancel()
                listener.closeAll()
                shared.close()
            }
        }

    @Test
    fun aServeRightAfterTheCloseOfTheLastListenerOnTheSameChannelSucceeds() =
        recordedBlocking {
            val shared =
                UdpSocket
                    .bind(
                        BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral),
                        bufferFactory = leakedMemory(),
                    ).shareQuic(this)
            // The listener's last sends, its CONNECTION_CLOSEs, never return: its pump lets go only at its drain bound.
            val hanging = AtomicInt(0)
            val faulty = FaultyChannel(shared.quic) { _, _ -> if (hanging.load() == 1) SendFault.Hangs else SendFault.Passes }
            try {
                repeat(ROUNDS) { round ->
                    val served = serveQuicOnCore(faulty, platformTlsConfig(), coreTestOptions.forServer(), memory = leakedMemory())
                    val listener = assertIs<QuicServe.Serving<QuicListener>>(served, "round $round").value
                    val handlers = launch { listener.serve { acceptEachStream(::sharedPortEcho) } }
                    val client = connectCore(realClock, shared.localAddress.port.number, loops = realClock.loops)
                    assertSharedPortEchoes(client.connection.public(), round)
                    hanging.store(1)
                    handlers.cancel()
                    listener.closeAll()
                    hanging.store(0)
                    client.connection.closeNow(QuicError.NoError)
                }
            } finally {
                shared.close()
            }
        }

    /**
     * The close is asked on the thread of the connection's own loop, by code that runs there. The pass that closes the socket is a later one,
     * so the pump ends in it as in any other close, and the caller goes on where it was, with the channel free.
     */
    @Test
    fun aCloseAskedOnTheLoopsOwnThreadReturnsWithTheChannelFree() =
        overALentChannel { connection, channel ->
            withContext(connection.dispatcher) {
                val loop = currentThreadId()
                assertTrue(onAClientLoop(), "on ${currentThreadName()}")
                assertSame(ShutdownReport.Clean, withContext(NonCancellable) { connection.close(Shutdown.Immediate) })
                assertTrue(claimable(channel), "the channel is free")
                assertEquals(loop, currentThreadId(), "the caller goes on where it closed")
            }
        }

    /**
     * A caller with no dispatcher of its own waits for the end. It is resumed by the loop, in the pass that closes the socket and lets go of the
     * channel; its code runs on another thread.
     */
    @Test
    fun aCallerWithNoDispatcherLearnsOfTheEndOffTheLoop() =
        overALentChannel { connection, channel ->
            val told =
                async(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                    connection.awaitEnd()
                    currentThreadName() to claimable(channel)
                }
            connection.close(Shutdown.Immediate)
            val (thread, free) = told.await()
            assertFalse(isAClientLoop(thread), "the caller's code ran on $thread")
            assertTrue(free, "the channel is free")
        }

    private fun overALentChannel(body: suspend CoroutineScope.(QuicConnection, AnyPeerDatagramChannel) -> Unit) =
        recordedBlocking {
            val loops = LoopSet(1, clock = realClock, stack = testNetStack)
            val (listener, handlers) = echoingOwnedListener()
            val shared =
                UdpSocket
                    .bind(BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral), bufferFactory = leakedMemory())
                    .shareQuic(this)
            try {
                val connection = lentClient(shared.quic, listener.port.number, loops).connection.public()
                assertSharedPortEchoes(connection, 0)
                body(connection, shared.quic)
            } finally {
                handlers.cancel()
                listener.closeAll()
                shared.close()
                loops.close()
            }
        }

    private fun onAClientLoop(): Boolean = isAClientLoop(currentThreadName())

    private fun isAClientLoop(thread: String): Boolean = thread.startsWith(LOOP_THREAD) && !thread.contains("handler")

    private suspend fun dial(
        channel: AnyPeerDatagramChannel,
        port: Int,
    ): QuicConnection {
        val at = SocketAddress(IpAddress(LENT_LOOPBACK), Port(port))
        return assertIs<QuicConnect.Connected<QuicConnection>>(
            connectQuicOnCore(channel, at, Host("localhost"), coreTestOptions, LENT_WAIT, realClock.clocks, memory = leakedMemory()),
        ).value
    }

    private companion object {
        const val ROUNDS = 3
    }
}
