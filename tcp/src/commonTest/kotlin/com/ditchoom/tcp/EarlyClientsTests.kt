@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readCopyOrNull
import com.ditchoom.transport.readString
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * A client that connects after the server bound and before anything collects the accepted connections waits for the collector, as
 * it does in a kernel's backlog, and is the collector's first connection: in the order the clients came, with what it sent (and
 * its end) readable, over TLS as over plain TCP. A client reset while it waited is not handed out. On Node the connection is
 * accepted by the runtime before the collect, which [NodeEarlyClientsTests] forces; here the order is the one a user writes.
 */
class EarlyClientsTests {
    private class Open(
        val server: PlatformTcpListener,
        val accepted: Flow<TcpEngine>,
        val client: TcpConfig,
    )

    /** Binds loopback without collecting; null where the platform cannot terminate TLS (recorded as a skip). */
    private suspend fun open(tls: Boolean): Open? {
        val config = TransportConfig.Default.leaked()
        val server = PlatformTcpListener.allocate(TcpConfig.server(config, tls = if (tls) testServerTls() else ServerTls.Plaintext))
        if (tls && server !is TlsTerminatingServer) {
            server.close()
            recordSkip(
                EarlyClientsTests::class,
                SkipReason.TransportUnavailable("TCP server TLS is not implemented on this platform yet"),
                gate = SkipGate.HostCannotProvideIt("server TLS"),
            )
            return null
        }
        val accepted = server.bindLoopback()
        val base = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)
        return Open(server, accepted, TcpConfig.client(base, tls = if (tls) TlsConfig.Insecure else ClientTls.Plaintext))
    }

    private suspend fun Open.dial(): TcpConnection =
        TcpConnection.connect(Dial(LOOPBACK_V4, server.port()), client).orReturn {
            error("no connection: $it")
        }

    private suspend fun inOrder() {
        val open = open(tls = false) ?: return
        // Everything opened is closed where it is opened to, so a failed assertion leaves no socket behind for the next test.
        val opened = mutableListOf<TcpConnection>()
        try {
            coroutineScope {
                val clients =
                    (0 until 3).map { i ->
                        // The queue's order is the order the server finished each handshake, not the order the connects returned.
                        open.dial().also {
                            opened += it
                            it.write { writeText("early $i") }.orThrow()
                            awaitQueuedAtListener(open.server.port().number, i + 1)
                        }
                    }
                check(clients.size == 3)
                val taken = Channel<TcpEngine>(Channel.UNLIMITED)
                val collecting = launch { open.accepted.collect { taken.send(it) } }
                try {
                    val first = (0 until 3).map { withTimeout(20.seconds) { taken.receive().also { opened += it.asTestConnection() } } }
                    assertEquals(listOf("early 0", "early 1", "early 2"), first.map { it.readString(deadline = 10.seconds) })
                    // A client after the collect started is served too: the collect goes on beyond what waited.
                    val late = open.dial().also { opened += it }
                    late.write { writeText("late") }.orThrow()
                    val lateConnection = withTimeout(20.seconds) { taken.receive().also { opened += it.asTestConnection() } }
                    assertEquals("late", lateConnection.readString(deadline = 10.seconds))
                } finally {
                    collecting.cancelAndJoin()
                    // Accepted and not yet taken by the body.
                    while (true) opened += taken.tryReceive().getOrNull()?.asTestConnection() ?: break
                }
            }
        } finally {
            opened.forEach { it.closeInBackground() }
            open.server.close()
        }
    }

    private suspend fun sentAndEnded(tls: Boolean) {
        val open = open(tls) ?: return
        try {
            coroutineScope {
                // Dialled concurrently: a TLS client's connect needs the server's side of the handshake, which only a
                // running accept loop gives on platforms that handshake there. Plain TCP connects at once either way.
                val dialled =
                    async {
                        open.dial().also {
                            it.write { writeText("bye") }.orThrow()
                            it.closeWriteIfPossible()
                        }
                    }
                val taken = Channel<TcpEngine>(Channel.UNLIMITED)
                val collecting = launch { open.accepted.collect { taken.send(it) } }
                val connection = withTimeout(20.seconds) { taken.receive() }
                val client = dialled.await()
                assertEquals("bye", connection.readString(deadline = 10.seconds))
                assertNull(connection.readCopyOrNull(Deadline.Within(10.seconds)), "the peer's end follows what it sent")
                // Its end ended its direction only: this side still writes.
                connection.write { writeText("ack") }.orThrow()
                assertEquals("ack", client.readString(deadline = 10.seconds))
                connection.close()
                client.closeInBackground()
                collecting.cancelAndJoin()
            }
        } finally {
            open.server.close()
        }
    }

    private suspend fun resetThenKept(tls: Boolean) {
        val open = open(tls) ?: return
        try {
            val doomed = open.dial()
            doomed.abort()
            val keeper = open.dial()
            keeper.write { writeText("keeper") }.orThrow()
            // Where a platform hands out the reset connection it fails; the one that is read is the keeper's.
            val seen =
                coroutineScope {
                    val taken = Channel<TcpEngine>(Channel.UNLIMITED)
                    val collecting = launch { open.accepted.collect { taken.send(it) } }
                    var text: String? = null
                    while (text == null) {
                        val connection = withTimeout(20.seconds) { taken.receive() }
                        try {
                            text = connection.readString(deadline = 10.seconds)
                        } catch (_: TransportException) {
                        } finally {
                            connection.close()
                        }
                    }
                    collecting.cancelAndJoin()
                    text
                }
            assertEquals("keeper", seen)
            keeper.closeInBackground()
        } finally {
            open.server.close()
        }
    }

    @Test
    fun earlyPlainClientsAreTheFirstConnectionsInOrder() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            inOrder()
        }

    @Test
    fun anEarlyPlainClientThatSentAndEndedIsReadable() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            sentAndEnded(tls = false)
        }

    @Test
    fun anEarlyTlsClientThatSentAndEndedIsReadable() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            if (skippedOnArt(EarlyClientsTests::class, ART_NO_HALF_CLOSE)) return@runTestNoTimeSkipping
            sentAndEnded(tls = true)
        }

    @Test
    fun anEarlyPlainClientThatResetIsNotTheKeepers() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            resetThenKept(tls = false)
        }
}
