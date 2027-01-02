@file:OptIn(InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.write
import com.ditchoom.tcp.RawTlsPeer.Seen
import com.ditchoom.tcp.internal.seat.SeatAcceptedTcpConnection
import com.ditchoom.tcp.internal.seat.SeatTcpConnection
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.bytesOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A graceful close loses nothing, even with bytes the peer sent that this side never read. Closing a socket with unread bytes
 * resets the connection (RFC 1122 4.2.2.13, RFC 2525 2.17), and a reset lets the peer's stack throw away what it has not yet
 * read: our data, our close_notify. The order is forced, with no timing: the peer's bytes have arrived (the kernel says so) and
 * stay unread, this side writes and closes, and only then does the peer read.
 */
class CloseLosesNothingTests {
    /** Returns once the kernel holds bytes for [channel] that nobody read: a second selector on it, which reads nothing. */
    private fun awaitUnread(channel: SocketChannel) {
        Selector.open().use { selector ->
            val key = channel.register(selector, SelectionKey.OP_READ)
            check(selector.select(HANG_GUARD.inWholeMilliseconds) == 1) { "the peer's bytes never arrived" }
            key.cancel()
            selector.selectNow()
        }
    }

    /** What a plain peer read once it began: every byte, and whether the connection then ended or was reset. */
    private data class PlainSeen(
        val bytes: Int,
        val reset: Boolean,
    )

    private fun readPlain(peer: Socket): PlainSeen {
        var bytes = 0
        val into = ByteArray(1 shl 14)
        try {
            while (true) {
                val n = peer.getInputStream().read(into)
                if (n < 0) return PlainSeen(bytes, reset = false)
                bytes += n
            }
        } catch (_: SocketException) {
            return PlainSeen(bytes, reset = true)
        }
    }

    @Test
    fun aPlainClientClosedWithUnreadBytesDeliversEverythingThenTheEnd() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                val accepting = async(Dispatchers.IO) { listener.accept() }
                val client =
                    TcpConnection
                        .connect(Dial("127.0.0.1", listener.localPort), ClientTls.Plaintext, config = TransportConfig.Default)
                        .fold({ it }, { why -> error("no connection: $why") })
                withContext(Dispatchers.IO) {
                    val peer = withTimeout(HANG_GUARD) { accepting.await() }
                    peer.use {
                        peer.getOutputStream().write(ByteArray(UNREAD) { 7 })
                        peer.getOutputStream().flush()
                        awaitUnread((client.engine as SeatTcpConnection).nioChannel)
                        client.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                        client.closeInBackground()
                        assertEquals(PlainSeen(14, reset = false), readPlain(peer))
                    }
                }
            }
        }

    @Test
    fun aPlainAcceptedSocketClosedWithUnreadBytesDeliversEverythingThenTheEnd() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            ServerSocketChannel.open().use { listener ->
                listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                val port = (listener.localAddress as InetSocketAddress).port
                withContext(Dispatchers.IO) {
                    Socket(InetAddress.getByName("127.0.0.1"), port).use { peer ->
                        val accepted = listener.accept()
                        val server = SeatAcceptedTcpConnection(accepted, TcpConfig.client(TransportConfig.Default))
                        peer.getOutputStream().write(ByteArray(UNREAD) { 7 })
                        peer.getOutputStream().flush()
                        awaitUnread(server.nioChannel)
                        server.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                        server.close()
                        assertEquals(PlainSeen(14, reset = false), readPlain(peer))
                    }
                }
            }
        }

    @Test
    fun aTlsClientClosedWithUnreadBytesDeliversEverythingThenTheCloseNotifyThenTheEnd() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            RawTlsPeer().use { peer ->
                val handshaking = async(Dispatchers.IO) { peer.accept().also { peer.handshake() } }
                val client =
                    TcpConnection
                        .connect(
                            Dial("127.0.0.1", peer.port),
                            TcpConfig.client(TransportConfig.Default.withConnectTimeout(HANG_GUARD), tls = TlsConfig.Insecure),
                        ).fold({ it }, { why -> error("no connection: $why") })
                withTimeout(HANG_GUARD) { handshaking.await() }
                withContext(Dispatchers.IO) {
                    peer.sendData(UNREAD)
                    awaitUnread((client.engine as SeatTcpConnection).nioChannel)
                    client.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                    client.closeInBackground()
                    assertEquals(listOf(Seen.Data(14), Seen.CloseNotify, Seen.Fin), withTimeout(HANG_GUARD) { peer.readAll() })
                }
            }
        }

    @Test
    fun aTlsAcceptedSocketClosedWithUnreadBytesDeliversEverythingThenTheEnd() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val closed = CompletableDeferred<Unit>()
            // The peer sends only once the server's handshake is over: bytes that came with the handshake's last flight are read with
            // it, and none would be left in the kernel for the close to meet.
            val handshaken = CompletableDeferred<Unit>()
            withTlsServer(
                CloseLosesNothingTests::class,
                handler = {
                    handshaken.complete(Unit)
                    awaitUnread((this.engine as SeatTcpConnection).nioChannel)
                    write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                    closeInBackground()
                    closed.complete(Unit)
                },
            ) { port ->
                val seen =
                    withContext(Dispatchers.IO) {
                        trustingContext().socketFactory.createSocket("127.0.0.1", port).use { raw ->
                            val peer = raw as SSLSocket
                            peer.soTimeout = HANG_GUARD.inWholeMilliseconds.toInt()
                            peer.startHandshake()
                            withTimeout(HANG_GUARD) { handshaken.await() }
                            peer.getOutputStream().write(ByteArray(UNREAD) { 7 })
                            peer.getOutputStream().flush()
                            withTimeout(HANG_GUARD) { closed.await() }
                            readPlain(peer)
                        }
                    }
                assertEquals(PlainSeen(14, reset = false), seen)
            }
        }

    /**
     * A second close is only a second ask: the first one's drain goes on. The channel stays open for the peer's end (its bytes
     * unread meanwhile would reset the connection if it closed), and closes once the peer ends.
     */
    private suspend fun assertDrainsOnAfterTwoCloses(channel: SocketChannel) {
        assertTrue(channel.isOpen, "a second close shut the channel while the peer had not ended")
    }

    private suspend fun awaitClosed(channel: SocketChannel) {
        withTimeout(HANG_GUARD) { while (channel.isOpen) delay(5.milliseconds) }
    }

    @Test
    fun aPlainClientClosedTwiceWithUnreadBytesKeepsDrainingUntilThePeerEnds() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                val accepting = async(Dispatchers.IO) { listener.accept() }
                val client =
                    TcpConnection
                        .connect(Dial("127.0.0.1", listener.localPort), ClientTls.Plaintext, config = TransportConfig.Default)
                        .fold({ it }, { why -> error("no connection: $why") })
                val channel = (client.engine as SeatTcpConnection).nioChannel
                withContext(Dispatchers.IO) {
                    val peer = withTimeout(HANG_GUARD) { accepting.await() }
                    peer.use {
                        peer.getOutputStream().write(ByteArray(UNREAD) { 7 })
                        peer.getOutputStream().flush()
                        awaitUnread(channel)
                        client.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                        client.closeInBackground()
                        client.closeInBackground()
                        assertDrainsOnAfterTwoCloses(channel)
                        assertEquals(PlainSeen(14, reset = false), readPlain(peer))
                        assertDrainsOnAfterTwoCloses(channel)
                        peer.close()
                        awaitClosed(channel)
                    }
                }
            }
        }

    @Test
    fun aPlainAcceptedSocketClosedTwiceWithUnreadBytesKeepsDrainingUntilThePeerEnds() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            ServerSocketChannel.open().use { listener ->
                listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                val port = (listener.localAddress as InetSocketAddress).port
                withContext(Dispatchers.IO) {
                    Socket(InetAddress.getByName("127.0.0.1"), port).use { peer ->
                        val accepted = listener.accept()
                        val server = SeatAcceptedTcpConnection(accepted, TcpConfig.client(TransportConfig.Default))
                        peer.getOutputStream().write(ByteArray(UNREAD) { 7 })
                        peer.getOutputStream().flush()
                        awaitUnread(server.nioChannel)
                        server.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                        server.close()
                        server.close()
                        assertDrainsOnAfterTwoCloses(server.nioChannel)
                        assertEquals(PlainSeen(14, reset = false), readPlain(peer))
                        assertDrainsOnAfterTwoCloses(server.nioChannel)
                        peer.close()
                        awaitClosed(server.nioChannel)
                    }
                }
            }
        }

    @Test
    fun aTlsClientClosedTwiceWithUnreadBytesKeepsDrainingUntilThePeerEnds() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            RawTlsPeer().use { peer ->
                val handshaking = async(Dispatchers.IO) { peer.accept().also { peer.handshake() } }
                val client =
                    TcpConnection
                        .connect(
                            Dial("127.0.0.1", peer.port),
                            TcpConfig.client(TransportConfig.Default.withConnectTimeout(HANG_GUARD), tls = TlsConfig.Insecure),
                        ).fold({ it }, { why -> error("no connection: $why") })
                withTimeout(HANG_GUARD) { handshaking.await() }
                val channel = (client.engine as SeatTcpConnection).nioChannel
                withContext(Dispatchers.IO) {
                    peer.sendData(UNREAD)
                    awaitUnread(channel)
                    client.write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                    client.closeInBackground()
                    client.closeInBackground()
                    assertEquals(listOf(Seen.Data(14), Seen.CloseNotify, Seen.Fin), withTimeout(HANG_GUARD) { peer.readAll() })
                    assertDrainsOnAfterTwoCloses(channel)
                    peer.close()
                    awaitClosed(channel)
                }
            }
        }

    @Test
    fun aTlsAcceptedSocketClosedTwiceWithUnreadBytesKeepsDrainingUntilThePeerEnds() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val closed = CompletableDeferred<SocketChannel>()
            val handshaken = CompletableDeferred<Unit>()
            withTlsServer(
                CloseLosesNothingTests::class,
                handler = {
                    handshaken.complete(Unit)
                    val channel = (this.engine as SeatTcpConnection).nioChannel
                    awaitUnread(channel)
                    write(bytesOf("hello, goodbye")).fold({ }, { error("not sent: $it") })
                    closeInBackground()
                    closeInBackground()
                    closed.complete(channel)
                },
            ) { port ->
                withContext(Dispatchers.IO) {
                    trustingContext().socketFactory.createSocket("127.0.0.1", port).use { raw ->
                        val peer = raw as SSLSocket
                        peer.soTimeout = HANG_GUARD.inWholeMilliseconds.toInt()
                        peer.startHandshake()
                        withTimeout(HANG_GUARD) { handshaken.await() }
                        peer.getOutputStream().write(ByteArray(UNREAD) { 7 })
                        peer.getOutputStream().flush()
                        val channel = withTimeout(HANG_GUARD) { closed.await() }
                        assertEquals(PlainSeen(14, reset = false), readPlain(peer))
                        assertDrainsOnAfterTwoCloses(channel)
                        raw.close()
                        awaitClosed(channel)
                    }
                }
            }
        }

    private fun trustingContext(): SSLContext =
        SSLContext.getInstance("TLS").apply {
            init(
                null,
                arrayOf<TrustManager>(
                    object : X509TrustManager {
                        override fun checkClientTrusted(
                            chain: Array<java.security.cert.X509Certificate>,
                            authType: String,
                        ) = Unit

                        override fun checkServerTrusted(
                            chain: Array<java.security.cert.X509Certificate>,
                            authType: String,
                        ) = Unit

                        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
                    },
                ),
                null,
            )
        }

    private companion object {
        val HANG_GUARD = 60.seconds
        const val UNREAD = 2_000
    }
}
