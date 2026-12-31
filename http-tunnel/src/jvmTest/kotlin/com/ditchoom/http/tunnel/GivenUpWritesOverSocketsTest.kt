@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.Authority
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Versions
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.httpClient
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.h2.server.bindHttp2
import com.ditchoom.http.server.servedBy
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Writes that gave up hand their buffers back over a real connection whose peer reads nothing: what their owners put into them afterwards
 * never reaches that peer, however late it reads. Several streams write at once, so that a write call of the connection has the bytes of
 * more than one of them. The peer is the JDK's own socket and TLS.
 */
class GivenUpWritesOverSocketsTest {
    @Test
    fun answersOfAServer() = answers(Wire.Plain)

    @Test
    fun answersOfAServerOverTls() = answers(Wire.Tls)

    @Test
    fun contentOfRequests() = content(Wire.Plain)

    @Test
    fun contentOfRequestsOverTls() = content(Wire.Tls)

    @Test
    fun tunnels() = tunnels(Wire.Plain)

    @Test
    fun tunnelsOverTls() = tunnels(Wire.Tls)

    @Test
    fun contentOverHttp11() = contentOverHttp11(Wire.Plain)

    @Test
    fun contentOverHttp11AndTls() = contentOverHttp11(Wire.Tls)

    private enum class Wire { Plain, Tls }

    private fun answers(wire: Wire) =
        runBlocking(Dispatchers.Default) {
            val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.leaked())
            val gaveUp = AtomicInteger()
            val all = CompletableDeferred<Unit>()
            val security =
                when (wire) {
                    Wire.Plain -> ServerTls.Plaintext
                    Wire.Tls -> TlsServerConfig.of(TunnelOverTlsTests.identity())
                }
            val server =
                owner
                    .bindHttp2(BindTo.at(LOOPBACK, LocalPort.Ephemeral), security)
                    .servedBy {
                        respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)) {
                            writesUntilOneGivesUp(this)
                            if (gaveUp.incrementAndGet() == STREAMS) all.complete(Unit)
                        }
                    }.fold({ it }, { error("$it") })
            withContext(Dispatchers.IO) {
                dialled(server.port.number, wire).use { peer ->
                    peer.soTimeout = QUIET_MS
                    val asked = (0 until STREAMS).map { frame(HEADERS, END_HEADERS or END_STREAM, 2 * it + 1, REQUEST) }
                    peer.getOutputStream().write(asked.fold(PREFACE + wideOpen(), ByteArray::plus))
                    all.await()
                    assertOnlyWhatWasWritten(peer.getInputStream())
                }
            }
            owner.shutdown(Shutdown.Immediate).let { }
        }

    private fun content(wire: Wire) =
        withListener(wire, "h2") { owner, port, accepted ->
            val connection = owner.connectHttp2(link(port, wire), Origin.Http("127.0.0.1", port)).fold({ it }, { error("$it") })
            val peer = accepted.await()
            peer.getOutputStream().write(wideOpen())
            coroutineScope {
                List(STREAMS) {
                    async {
                        val head = RequestHead(Method.Post, RequestTarget("/"), HttpVersion.Http2, FieldList(BufferFactory.managed()))
                        connection.exchange(head) { writesUntilOneGivesUp(body) }.fold({ }, { })
                    }
                }.awaitAll()
            }
            assertOnlyWhatWasWritten(peer.getInputStream())
        }

    private fun tunnels(wire: Wire) =
        withListener(wire, "h2") { owner, port, accepted ->
            val answering =
                async(Dispatchers.IO) {
                    val peer = accepted.await()
                    peer.getOutputStream().write(wideOpen())
                    val from = peer.getInputStream()
                    from.readNBytes(PREFACE.size)
                    var opened = 0
                    while (opened < STREAMS) {
                        val head = from.readNBytes(FRAME_HEAD)
                        from.readNBytes(((head[1].toInt() and 0xFF) shl 8) or (head[2].toInt() and 0xFF))
                        if (head[3].toInt() != HEADERS) continue
                        opened++
                        peer.getOutputStream().write(frame(HEADERS, END_HEADERS, head[8].toInt(), byteArrayOf(STATUS_200)))
                    }
                    peer
                }
            val connection = owner.connectHttp2(link(port, wire), Origin.Http("127.0.0.1", port)).fold({ it }, { error("$it") })
            val tunnels = Http2Tunnels(connection, this)
            coroutineScope {
                val request = TunnelRequest.Upgrade(Authority("a"), RequestTarget("/"), ProtocolName.WebSocket)
                val open = List(STREAMS) { assertIs<TunnelOpen.Opened>(tunnels.open(request)).stream }
                try {
                    val peer = answering.await()
                    open.map { async { writesUntilOneGivesUp(it) } }.awaitAll()
                    assertOnlyWhatWasWritten(peer.getInputStream())
                } finally {
                    // Each holds the head of its answer until it is let go of, also when its connection is over.
                    for (tunnel in open) tunnel.abort()
                }
            }
        }

    /** One call to a connection: the content of more than one never shares a link here. */
    private fun contentOverHttp11(wire: Wire) =
        withListener(wire, "http/1.1") { owner, port, accepted ->
            val origin = if (wire == Wire.Plain) "http" else "https"
            val http = owner.httpClient(HttpSettings.Default.withTls(TlsConfig.Insecure).withVersions(Versions.Only(HttpVersion.Http11)))
            val content = HttpContent.streamed("text/plain", TransferTotal.Unknown) { writesUntilOneGivesUp(this) }
            // The write that gave up ends this connection with a reset, and Windows drops what its peer had not read by then: some is read before.
            val before = async(Dispatchers.IO) { accepted.await().getInputStream().readNBytes(READ_BEFORE) }
            http.send(HttpRequest.of(Method.Post, "$origin://127.0.0.1:$port/").withContent(content)) { }.let { }
            assertOnlyWhatWasWritten(SequenceInputStream(ByteArrayInputStream(before.await()), accepted.await().getInputStream()))
        }

    private fun withListener(
        wire: Wire,
        protocol: String,
        test: suspend CoroutineScope.(ConnectionScope, Int, CompletableDeferred<Socket>) -> Unit,
    ) = runBlocking(Dispatchers.Default) {
        val owner = ConnectionScope(CoroutineScope(SupervisorJob()), TransportConfig.Default.leaked())
        ServerSocket().use { listener ->
            // What an accepted socket has for its peer's bytes is set before it listens.
            listener.receiveBufferSize = PEERS_ROOM
            listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            val accepted = CompletableDeferred<Socket>()
            launch(Dispatchers.IO) {
                val plain = listener.accept()
                plain.soTimeout = QUIET_MS
                accepted.complete(if (wire == Wire.Plain) plain else secured(plain, asServer = true, protocol))
            }
            try {
                test(owner, listener.localPort, accepted)
            } finally {
                accepted.await().close()
            }
        }
        owner.shutdown(Shutdown.Immediate).let { }
    }

    private fun link(
        port: Int,
        wire: Wire,
    ) = TcpConnection.transport(
        Dial("127.0.0.1", port),
        if (wire == Wire.Plain) ClientTls.Plaintext else TlsConfig.Insecure.withApplicationProtocols(listOf(ApplicationProtocol("h2"))),
        config = TransportConfig.Default.leaked(),
    )

    private fun dialled(
        port: Int,
        wire: Wire,
    ): Socket {
        val plain = Socket()
        plain.receiveBufferSize = PEERS_ROOM
        plain.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
        return if (wire == Wire.Plain) plain else secured(plain, asServer = false, "h2")
    }

    private fun secured(
        plain: Socket,
        asServer: Boolean,
        protocol: String,
    ): Socket {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        val store = KeyStore.getInstance("PKCS12").also { it.load(TunnelOverTlsTests.store.inputStream(), "secret".toCharArray()) }
        keys.init(store, "secret".toCharArray())
        val context = SSLContext.getInstance("TLS").also { it.init(keys.keyManagers, arrayOf(TrustsAll), null) }
        val socket = context.socketFactory.createSocket(plain, "127.0.0.1", plain.port, true) as SSLSocket
        socket.useClientMode = !asServer
        socket.sslParameters = socket.sslParameters.also { it.applicationProtocols = arrayOf(protocol) }
        socket.startHandshake()
        return socket
    }

    private object TrustsAll : X509TrustManager {
        override fun checkClientTrusted(
            chain: Array<X509Certificate>,
            authType: String,
        ) = Unit

        override fun checkServerTrusted(
            chain: Array<X509Certificate>,
            authType: String,
        ) = Unit

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    /** Writes the same buffer until the peer's side is full and a write gives up; then the buffer is this test's again, which writes over it. */
    private suspend fun writesUntilOneGivesUp(out: ByteOut) {
        val bytes = BufferFactory.Default.allocate(PIECE.bytes)
        bytes.fillWith(WRITTEN)
        while (true) {
            bytes.position(0)
            bytes.setLimit(PIECE)
            if (out.write(bytes, Deadline.Within(BOUND)).fold({ false }, { true })) break
        }
        bytes.fillWith(AFTERWARDS)
    }

    private fun PlatformBuffer.fillWith(byte: Byte) {
        resetForWrite()
        repeat(PIECE) { writeByte(byte) }
        resetForRead()
    }

    /** Reads until nothing more comes: what was written, and nothing of what was put into the buffers after their writes had returned. */
    private fun assertOnlyWhatWasWritten(from: InputStream) {
        val into = ByteArray(64 * 1024)
        var written = 0L
        var afterwards = 0L
        var run = 0
        try {
            while (true) {
                val n = from.read(into)
                if (n < 0) break
                for (i in 0 until n) {
                    if (into[i] == WRITTEN) written++
                    // A few equal bytes may be of a frame's head; a long run of them is content.
                    run = if (into[i] == AFTERWARDS) run + 1 else 0
                    if (run == A_FEW) {
                        afterwards += A_FEW
                    } else if (run > A_FEW) {
                        afterwards++
                    }
                }
            }
        } catch (_: java.io.IOException) {
            // Nothing for a while, or the connection was cut: what came before it counts.
        }
        assertTrue(written > 0, "the peer got content")
        assertEquals(
            0L,
            afterwards,
            "beside $written bytes that were written, so many were put into the buffers after their writes had returned",
        )
    }

    private companion object {
        val LOOPBACK = IpAddress("127.0.0.1")
        const val STREAMS = 8
        const val PIECE = 16 * 1024
        const val PEERS_ROOM = 16 * 1024
        const val A_FEW = 32

        /** More than the head of a request, and less than the peer's side has room for. */
        const val READ_BEFORE = 4 * 1024
        const val QUIET_MS = 5_000
        val BOUND = 500.milliseconds
        const val WRITTEN = 'a'.code.toByte()
        const val AFTERWARDS = 'Z'.code.toByte()

        val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray()

        // RFC 7541 appendix A: `:method GET`, `:scheme http`, `:path /`; then `:authority: a`, a literal that is not indexed.
        val REQUEST = byteArrayOf(0x82.toByte(), 0x86.toByte(), 0x84.toByte(), 0x01, 0x01, 'a'.code.toByte())
        const val STATUS_200 = 0x88.toByte()
        const val FRAME_HEAD = 9
        const val HEADERS = 1
        const val SETTINGS = 4
        const val WINDOW_UPDATE = 8
        const val ACK = 1
        const val END_STREAM = 1
        const val END_HEADERS = 4

        /** SETTINGS with the extended CONNECT of RFC 8441 and the largest stream window, their acknowledgement, and as large a window of the connection: only TCP holds a writer back. */
        fun wideOpen(): ByteArray =
            frame(SETTINGS, 0, 0, byteArrayOf(0, 8) + int32(1) + byteArrayOf(0, 4) + int32(Int.MAX_VALUE)) + frame(SETTINGS, ACK, 0) +
                frame(WINDOW_UPDATE, 0, 0, int32(Int.MAX_VALUE - 65_535))

        fun int32(value: Int) = ByteArray(4) { (value ushr (24 - 8 * it)).toByte() }

        fun frame(
            type: Int,
            flags: Int,
            stream: Int,
            payload: ByteArray = ByteArray(0),
        ): ByteArray =
            byteArrayOf(
                (payload.size ushr 16).toByte(),
                (payload.size ushr 8).toByte(),
                payload.size.toByte(),
                type.toByte(),
                flags.toByte(),
            ) +
                int32(stream) + payload
    }
}
