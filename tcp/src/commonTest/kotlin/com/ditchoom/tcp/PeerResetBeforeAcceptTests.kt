@file:OptIn(InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.transport.AcceptFailed
import com.ditchoom.transport.HandshakeRefused
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A peer that wrote and then reset before the server accepted: the accept still hands the connection over, and its reads tell what
 * arrived and then the reset. An option the system refuses on such a socket (macOS answers "Invalid argument" to any option set on a
 * connection that was reset) is the peer's doing, never a reason to refuse the connection or to report another reason. The order is
 * forced: the listener is bound and the peer is gone before anything collects, so the accept finds a socket that is already reset.
 *
 * Run where this library's listener, or its runtime's, makes the accept: the JVM, Android, Node and Linux each have a class of it.
 * Network.framework accepts by itself, whether anything collects or not, and a peer that reset before it did is dropped by the system with no
 * word to anybody: `ApplePeerResetTests` has what is promised there.
 */
abstract class PeerResetBeforeAcceptTests {
    @Test
    fun aPlainPeerThatWroteAndResetBeforeTheAcceptIsHandedOverWithItsBytesThenItsReset() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            val config = TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer)
            val server = TcpListener.bindLoopback(0, config).orReturn { error("not bound: $it") }
            val seen = CompletableDeferred<Pair<List<Byte>, Any>>()
            val serving =
                CoroutineScope(Dispatchers.Default).launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    server.serve {
                        val bytes = ArrayList<Byte>()
                        while (true) {
                            val chunk =
                                read(Deadline.Within(5.seconds)) { copy() }.fold({ it }, { end ->
                                    seen.complete(bytes to end)
                                    return@serve
                                })
                            while (chunk.remaining() > 0) bytes += chunk.readByte()
                        }
                    }
                }
            try {
                val peer = connectRawTcpPeer(server.port.number)
                peer.write(ByteArray(PAYLOAD) { it.toByte() })
                peer.reset()
                serving.start()
                val (bytes, end) = withTimeout(20.seconds) { seen.await() }
                // Whatever the system kept of them: Windows drops unread bytes when the reset arrives (measured: none), the others keep all
                // 40 (the seat's own test, SeatAcceptedAfterResetTest, reads them all on a JVM where the system keeps them).
                assertEquals(List(PAYLOAD) { it.toByte() }.take(bytes.size), bytes, "the bytes the peer wrote before it reset")
                assertEquals(End.PeerReset::class, end::class, "then the reset, not $end")
                while (true) {
                    val fact = events.channel.tryReceive().getOrNull() ?: break
                    assertTrue(fact !is AcceptFailed, "the accept refused the connection: $fact")
                }
            } finally {
                // The connection ends when its handler has returned, which comes after the handler told the test what it saw: a test that
                // ends before that ends with the connection still open, and a count of open sockets taken then counts it.
                server.stopAccepting()
                serving.cancelAndJoin()
            }
        }

    @Test
    fun aTlsPeerThatResetBeforeTheAcceptIsToldAsAResetNotAsAnOptionFailure() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val events = ServerEvents()
            val config = TransportConfig.Default.leaked().observe(AllLayers.Info, events.observer)
            val bound = TcpListener.bindLoopback(0, config, tls = testServerTls())
            val server =
                bound.fold({ it }, { why ->
                    if ((why as? com.ditchoom.transport.NotBound.BadSetup.TlsSetup)?.fault ==
                        TransportFailure.Tls.IdentityUnusable(com.ditchoom.transport.TlsIdentityFault.ServerTlsUnsupported)
                    ) {
                        return@runTestNoTimeSkipping
                    }
                    error("not bound: $why")
                })
            val serving = CoroutineScope(Dispatchers.Default).launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { server.serve { } }
            try {
                val peer = connectRawTcpPeer(server.port.number)
                peer.reset()
                serving.start()
                val refused = events.next<HandshakeRefused>()
                val failure = assertIs<TransportException>(refused.failure).failure
                // The handshake ends as a refused handshake, in the system's words for a reset (JVM: "Connection reset by peer"; the words differ
                // by platform), never as the option the system refused on the way.
                assertTrue("invalid argument" !in failure.toString().lowercase(), "the refused option reached the reason: $failure")
            } finally {
                // The connection ends when its handler has returned, which comes after the handler told the test what it saw: a test that
                // ends before that ends with the connection still open, and a count of open sockets taken then counts it.
                server.stopAccepting()
                serving.cancelAndJoin()
            }
        }

    private companion object {
        const val PAYLOAD = 40
    }
}
