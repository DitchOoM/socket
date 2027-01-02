@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.conscrypt.Conscrypt
import java.net.InetAddress
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration

/**
 * A write after the peer's close_notify was read. An engine then calls our direction done as well where that alert ends both (TLS 1.2; the
 * JDK's `SSLSocket.close` on 1.3, which says user_canceled first; Conscrypt), and a write is refused before it reaches the socket. That is the
 * peer's end, as on a socket whose peer closed, and never one of ours: who reads `End.ByUs` believes that this side chose it.
 */
class TlsWritesAfterThePeersCloseTests {
    private enum class Engine { Jdk, Google }

    private fun every(test: (String, Open) -> Unit) {
        for (engine in Engine.entries) {
            for (version in listOf("TLSv1.2", "TLSv1.3")) {
                test("$engine $version", open(Side.Client, version, if (engine == Engine.Google) Conscrypt.newProvider() else null))
            }
        }
    }

    /** The peer's close_notify arrives and is read: the clean end of its direction. */
    private fun Open.readThePeersClose() {
        peer.closeOutbound()
        arrive(seal(peer, ""), Int.MAX_VALUE)
        assertEquals(0, runBlocking { records.unwrap(Duration.INFINITE) }.remaining())
    }

    @Test
    fun aWriteTheEngineRefusesForThePeersCloseMetAPeerThatClosed() {
        val refusing = ArrayList<String>()
        every { row, open ->
            open.readThePeersClose()
            val first = runCatching { open.write("late") }.exceptionOrNull()
            // An engine that leaves our direction open sends it: whether anybody reads it is the socket's to say.
            if (first != null) {
                refusing += row
                assertIs<TransportFailure.Closed.BrokenPipe>(assertIs<TransportException>(first, row).failure, row)
                val second = assertFailsWith<TransportException>(row) { open.write("later") }
                assertIs<TransportFailure.Closed.BrokenPipe>(second.failure, row)
            }
        }
        assertEquals(listOf("Jdk TLSv1.2", "Google TLSv1.2", "Google TLSv1.3"), refusing)
    }

    @Test
    fun aWriteAfterOurOwnCloseIsOursWhateverThePeerSaid() =
        every { row, open ->
            open.readThePeersClose()
            runBlocking { open.records.sendCloseNotify(Duration.INFINITE) }
            repeat(2) {
                assertEquals(ClosedFault.WriteFinished, assertFailsWith<TransportException>(row) { open.write("late") }.failure, row)
            }
        }

    /** The first record waits at a full socket, the peer's close is read, and the engine seals no second one: the message did not all go. */
    @Test
    fun aMessageThePeersCloseCutIsNoWriteThatSucceeded() =
        runBlocking {
            for (pieces in listOf(1, 2)) {
                val open = open(Side.Client, "TLSv1.2")
                val full = CompletableDeferred<Unit>()
                open.socketFull = full
                val writing =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        assertFailsWith<TransportException>("$pieces pieces") {
                            if (pieces == 1) {
                                open.writing("x".repeat(LONGER_THAN_A_RECORD))
                            } else {
                                open.records.wrapAll(
                                    Duration.INFINITE,
                                ) { seal -> repeat(pieces) { seal(plainOf("x".repeat(LONGER_THAN_A_RECORD))) } }
                            }
                        }
                    }
                open.peer.closeOutbound()
                open.arrive(seal(open.peer, ""), Int.MAX_VALUE)
                assertEquals(0, open.records.unwrap(Duration.INFINITE).remaining())
                full.complete(Unit)
                assertIs<TransportFailure.Closed.BrokenPipe>(writing.await().failure, "$pieces pieces")
            }
        }

    /** A real server whose `SSLSocket.close` says its end, read by the client before it writes: a pooled connection, closed as it is used. */
    @Test
    fun aWriteOnAConnectionAJdkServerClosedEndsByThePeer() =
        runBlocking {
            for (version in listOf("TLSv1.2", "TLSv1.3")) {
                val server =
                    testServerTlsContext().serverSocketFactory.createServerSocket(
                        0,
                        1,
                        InetAddress.getLoopbackAddress(),
                    ) as SSLServerSocket
                server.enabledProtocols = arrayOf(version)
                val closing = thread(isDaemon = true) { (server.accept() as SSLSocket).apply { startHandshake() }.close() }
                val dial = Dial("127.0.0.1", server.localPort)
                val connection =
                    TcpConnection
                        .connect(
                            dial,
                            TlsConfig.Insecure,
                            config = TransportConfig.Default,
                        ).orReturn { error("$version: $it") }
                try {
                    val read = connection.read(Deadline.UntilClosed) { error("the server sends nothing") }
                    assertSame<Any>(End.PeerFinished, read.fold({ error("$version: read") }, { it }), version)
                    val late = connection.write { writeText("late") }
                    assertIs<End.PeerReset>(late.fold({ error("$version: sent") }, { it }), version)
                } finally {
                    connection.closeInBackground()
                    closing.join()
                    server.close()
                }
            }
        }

    private fun plainOf(text: String): BaseJvmBuffer = BufferFactory.managed().wrap(text.encodeToByteArray()).unwrapFully() as BaseJvmBuffer

    private companion object {
        const val LONGER_THAN_A_RECORD = 40_000
    }
}
