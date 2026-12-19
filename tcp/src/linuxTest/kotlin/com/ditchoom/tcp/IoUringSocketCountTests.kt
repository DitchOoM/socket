package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * [IoUringManager] releases the ring when its count of open sockets reaches zero, so the count must move
 * by exactly one per socket: up when its descriptor becomes the socket's, down when the socket gives it up.
 * Each test keeps a bound server open for its whole length, so a socket uncounted twice shows as a count
 * below the server's own instead of being hidden by the floor at zero.
 */
class IoUringSocketCountTests {
    /**
     * A client whose TCP connect succeeds and whose TLS handshake then fails closed its descriptor and
     * uncounted it, although it was only ever counted after the handshake.
     */
    @Test
    fun aClientWhoseTlsHandshakeFailsLeavesTheCountWhereItWas() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val accepted = server.bindLoopback()
            // The server hangs up on every connection, so a client's handshake reads end-of-stream.
            val acceptJob = launch(Dispatchers.Default) { accepted.collect { it.close() } }
            try {
                val withServer = IoUringManager.activeSockets
                val opened =
                    runCatching {
                        openOrThrow(
                            "127.0.0.1",
                            server.port().number,
                            (TransportConfig.Default.leaked().withConnectTimeout(5.seconds)).withTls(TlsConfig.Default),
                        )
                    }
                opened.getOrNull()?.close()
                assertTrue(opened.isFailure, "a TLS handshake with a server that hangs up must fail")
                assertSocketCountReturnsTo(withServer)
            } finally {
                acceptJob.cancel()
                server.close()
            }
        }

    /**
     * Closes racing on one socket — a read that saw the peer hang up, and the owner's close — close its
     * descriptor once and uncount it once. Two closers that both saw it open would close a descriptor
     * number the kernel may already have handed to another socket, and uncount a socket that is not theirs.
     */
    @Test
    fun concurrentClosesOfOneSocketUncountItOnce() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val server = PlatformTcpListener.allocate()
            val acceptedSockets = Channel<TcpConnection>(Channel.UNLIMITED)
            val accepted = server.bindLoopback()
            val acceptJob = launch(Dispatchers.Default) { accepted.collect { acceptedSockets.send(it) } }
            try {
                val withServer = IoUringManager.activeSockets
                repeat(ROUNDS) {
                    val client = TcpConnection.allocate()
                    client.open(Dial("127.0.0.1", server.port()))
                    val serverSide = acceptedSockets.receive()
                    val gate = CompletableDeferred<Unit>()
                    val closers =
                        List(CLOSERS) { launch(Dispatchers.Default) { gate.await().also { client.close() } } } +
                            List(CLOSERS) { launch(Dispatchers.Default) { gate.await().also { serverSide.close() } } }
                    gate.complete(Unit)
                    closers.joinAll()
                    // Each close is a goodbye on the ring (our FIN, then until the peer's end), so the count settles when both FINs came.
                    assertSocketCountReturnsTo(withServer)
                }
            } finally {
                acceptJob.cancel()
                server.close()
            }
        }

    private companion object {
        const val ROUNDS = 100
        const val CLOSERS = 8
    }
}
