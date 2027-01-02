@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Backlog
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Port
import com.ditchoom.buffer.writeText
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.descriptorExhaustion
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
    private fun observed(): Pair<TcpConfig, Channel<Observed>> {
        val events = Channel<Observed>(Channel.UNLIMITED)
        return TcpConfig.client(TransportConfig.Default.observe(Tcp.Info, Observer { events.trySend(it) })) to events
    }

    @Test
    fun aConnectionThatFailsToPrepareIsNullAndTold_andTheNextOneIsNot() =
        runTestNoTimeSkipping {
            val (config, events) = observed()
            var closed = 0
            val refused =
                config.preparingAccepted<String>(remotePort = 4242, serverPort = { 7000 }) {
                    closed++
                    throw TransportException(
                        IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5), PlatformDetail.Text("Invalid argument")),
                    )
                }
            assertNull(refused)
            assertEquals(1, closed, "what failed was given the one chance to close what it held")
            val fact = assertIs<AcceptFailed>(withTimeout(10.seconds) { events.receive() })
            assertEquals(4242, fact.remotePort)
            assertEquals<FailureKind>(FailureKind.unexpected, fact.failure.kind)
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

    /** A shortage passes: it costs the connection that met it, as any other failure to prepare one does, and never the server. */
    @Test
    fun aConnectionThatMeetsAFullDescriptorTableEndsAloneAndTheNextOneIsServed() =
        runTestNoTimeSkipping {
            val (config, events) = observed()
            val shortages =
                listOf(
                    TransportFailure.Connect.DescriptorsExhausted(
                        Dialed.Target(Dial("localhost", 7000)),
                        descriptorExhaustion(DescriptorTable.Process),
                        PlatformDetail.Text("no descriptor left"),
                    ),
                    TransportFailure.Resource.DescriptorsExhausted(
                        descriptorExhaustion(DescriptorTable.System),
                        PlatformDetail.Text("no descriptor left"),
                    ),
                )
            for (shortage in shortages) {
                assertNull(
                    config.preparingAccepted<String>(remotePort = 4242, serverPort = { 7000 }) { throw TransportException(shortage) },
                )
                assertEquals(4242, assertIs<AcceptFailed>(withTimeout(10.seconds) { events.receive() }).remotePort)
                assertEquals("ok", config.preparingAccepted(remotePort = 4243, serverPort = { 7000 }) { "ok" })
            }
        }

    /**
     * Connections reset before the server accepts them, on a server whose config sets TCP_NODELAY (a socket option that a
     * reset socket refuses on some platforms). Where the options of a reset connection are refused this is the failure that took
     * a server down; where they are not, the accepted connection simply ends. Either way the server goes on to the next client.
     */
    @Test
    fun aClientThatResetsBeforeItIsAcceptedDoesNotTakeTheServerDown() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val server =
                PlatformTcpListener.allocate(
                    TcpConfig.server(TransportConfig.Default.leaked()),
                )
            val accepted = server.bindLoopback()
            val client = TransportConfig.Default.leaked().withConnectTimeout(5.seconds)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val doomed =
                    TcpConnection.connect(Dial(LOOPBACK_V4, server.port()), ClientTls.Plaintext, config = client).orReturn {
                        error("no connection: $it")
                    }
                doomed.abort()
                val keeper =
                    TcpConnection.connect(Dial(LOOPBACK_V4, server.port()), ClientTls.Plaintext, config = client).orReturn {
                        error("no connection: $it")
                    }
                // The flow is cold: nothing was accepted before this, so the reset connection waited in the backlog.
                val serving = scope.launch { serveEchoing(server, accepted.map { it.asConnection() }) }
                keeper.write { writeText("still served") }.orThrow()
                assertEquals("still served", keeper.readString(deadline = 10.seconds))
                keeper.abort()
                serving.cancelAndJoin()
            } finally {
                scope.cancel()
                server.close()
            }
        }

    /**
     * Echoes every accepted connection on its own coroutine, ending it as a handler would: the reset client's connection, where
     * one is accepted at all, fails its echo, which ends that connection alone.
     */
    private suspend fun serveEchoing(
        listener: PlatformTcpListener,
        accepted: Flow<TcpConnection>,
    ) = SocketServer(listener, accepted, workers = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher).serve {
        try {
            echoUntilEnd()
        } catch (e: CancellationException) {
            throw e
        } catch (_: TransportException) {
        }
    }

    /**
     * The order, forced on a stepped scheduler: the accept delivered a connection and the server was stopped before the
     * coroutine that echoes it had its first turn. That connection is nobody else's to close, so it is closed anyway. Run on the
     * real sockets, the loser of this order showed as one socket counted open on the Linux lane.
     */
    @Test
    fun aServerStoppedBeforeTheEchoOfAnAcceptedConnectionBeganStillClosesIt() =
        runTest {
            val connection = FakeTcpConnection()
            lateinit var serving: Job
            val accepted =
                flow {
                    emit(connection.connection)
                    serving.cancel()
                    awaitCancellation()
                }
            serving = launch { serveEchoing(NoListener, accepted) }
            advanceUntilIdle()
            assertTrue(serving.isCancelled, "the server was stopped")
            assertFalse(connection.isOpen, "an accepted connection is closed even when its echo never began")
        }

    private object NoListener : PlatformTcpListener {
        override suspend fun bind(
            at: BindTo,
            backlog: Backlog,
        ): Flow<TcpEngine> = error("not bound here")

        override fun isListening(): Boolean = true

        override fun port(): Port = Port(1)

        override suspend fun close() = Unit
    }
}
