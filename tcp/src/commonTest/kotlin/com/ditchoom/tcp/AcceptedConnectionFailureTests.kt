@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.descriptorExhaustion
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Unavailable
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoTuning
import com.ditchoom.transport.SocketConnectionException
import com.ditchoom.transport.SocketException
import com.ditchoom.transport.SocketIOException
import com.ditchoom.transport.Tcp
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TcpListener
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readString
import com.ditchoom.transport.writeString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A failure that belongs to one accepted connection ends that connection and nothing else: its options, its seat on a loop,
 * a peer that is already gone. The listener and every other connection go on, and the observer is told.
 */
class AcceptedConnectionFailureTests {
    private fun observed(): Pair<TransportConfig, Channel<Observed>> {
        val events = Channel<Observed>(Channel.UNLIMITED)
        return TransportConfig.Default.observe(Tcp.Info, Observer { events.trySend(it) }) to events
    }

    @Test
    fun aConnectionThatFailsToPrepareIsNullAndTold_andTheNextOneIsNot() =
        runTestNoTimeSkipping {
            val (config, events) = observed()
            var closed = 0
            val refused =
                config.preparingAccepted<String>(remotePort = 4242, serverPort = { 7000 }) {
                    closed++
                    throw SocketIOException("Invalid argument")
                }
            assertNull(refused)
            assertEquals(1, closed, "what failed was given the one chance to close what it held")
            val fact = assertIs<AcceptFailed>(withTimeout(10.seconds) { events.receive() })
            assertEquals(4242, fact.remotePort)
            assertIs<Unavailable>(fact.failure)
            assertEquals("ok", config.preparingAccepted(remotePort = 4243, serverPort = { 7000 }) { "ok" })
        }

    @Test
    fun aCancellationIsNotAConnectionsFailure() =
        runTestNoTimeSkipping {
            val (config, events) = observed()
            val cancelled = CancellationException("collector gone")
            val thrown =
                assertFailsWith<CancellationException> {
                    config.preparingAccepted<String>(remotePort = 1, serverPort = { 7000 }) { throw cancelled }
                }
            assertSame(cancelled, thrown)
            assertTrue(events.tryReceive().isFailure, "nothing was told")
        }

    @Test
    fun anExhaustedDescriptorTableIsTheListenersAndEndsItAsItAlwaysDid() =
        runTestNoTimeSkipping {
            val (config, events) = observed()
            val exhausted =
                SocketConnectionException.Other(
                    ConnectionFailureReason.DescriptorsExhausted(descriptorExhaustion(DescriptorTable.Process)),
                    "no descriptor left",
                )
            val thrown =
                assertFailsWith<SocketConnectionException.Other> {
                    config.preparingAccepted<String>(remotePort = 1, serverPort = { 7000 }) { throw exhausted }
                }
            assertSame(exhausted, thrown)
            assertTrue(events.tryReceive().isFailure, "nothing was told")
        }

    /**
     * Connections reset before the server accepts them, on a server whose config sets TCP_NODELAY (a socket option that a
     * reset socket refuses on some platforms). Where the options of a reset connection are refused this is the failure that took
     * a server down; where they are not, the accepted connection simply ends. Either way the server goes on to the next client.
     */
    @Test
    fun aClientThatResetsBeforeItIsAcceptedDoesNotTakeTheServerDown() =
        runTestNoTimeSkipping {
            val server = TcpListener.allocate(TransportConfig.Default.leaked().withIo(IoTuning.Default.withNoDelay()))
            val accepted = server.bindLoopback()
            val client = TransportConfig.Default.leaked().withConnectTimeout(5.seconds)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val doomed = TcpConnection.connect(LOOPBACK_V4, server.port(), client).orReturn { error("no connection: $it") }
                doomed.abort()
                val keeper = TcpConnection.connect(LOOPBACK_V4, server.port(), client).orReturn { error("no connection: $it") }
                // The flow is cold: nothing was accepted before this, so the reset connection waited in the backlog.
                val serving =
                    scope.launch {
                        accepted.collect { connection ->
                            launch {
                                // The reset client's connection, where one is accepted at all, fails its echo: that ends it, as a handler would.
                                try {
                                    connection.echoUntilEnd()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: SocketException) {
                                } finally {
                                    withContext(NonCancellable) { connection.close() }
                                }
                            }
                        }
                    }
                keeper.writeString("still served")
                assertEquals("still served", keeper.readString(deadline = 10.seconds))
                keeper.close()
                serving.cancelAndJoin()
            } finally {
                scope.cancel()
                server.close()
            }
        }
}
