package com.ditchoom.socket

import com.ditchoom.data.readBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.file.Files
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * What a TLS peer sent before it ended the connection is read, however its last records and the end arrive.
 *
 * The peer is an [SSLEngine] over a plain socket, which puts its last data record and what follows it into one write.
 */
class TlsEndOfStreamTests {
    private val savedAsync = useAsyncChannels
    private val savedBlocking = useNioBlocking

    @AfterTest
    fun restoreClientMode() {
        useAsyncChannels = savedAsync
        useNioBlocking = savedBlocking
    }

    @Test
    fun dataBeforeACloseNotifyAsynchronousChannel() = clientReadsTheData(async = true) { it.size }

    @Test
    fun dataBeforeACloseNotifySelector() = clientReadsTheData(async = false) { it.size }

    @Test
    fun dataBeforeARecordThatIsCutOffAsynchronousChannel() = clientReadsTheData(async = true) { CUT_OFF }

    @Test
    fun dataBeforeARecordThatIsCutOffSelector() = clientReadsTheData(async = false) { CUT_OFF }

    @Test
    fun dataBeforeTheEndWithoutCloseNotify() = clientReadsTheData(async = true) { 0 }

    /** The peer sends [DATA] and [sentOf] bytes of its close_notify in one write, and closes. */
    private fun clientReadsTheData(
        async: Boolean,
        sentOf: (closeNotify: ByteArray) -> Int,
    ) = runBlocking(Dispatchers.IO) {
        useAsyncChannels = async
        useNioBlocking = false
        val dir = Files.createTempDirectory("tls-end").toFile()
        try {
            val engine = loopbackServerContext(dir).createSSLEngine().apply { useClientMode = false }
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                thread(isDaemon = true, name = "tls-end-peer") {
                    listener.accept().use { socket ->
                        val peer = Peer(engine, socket)
                        peer.handshake()
                        val data = peer.seal(byteArrayOf(DATA))
                        engine.closeOutbound()
                        val closeNotify = peer.seal(ByteArray(0))
                        socket.getOutputStream().write(data + closeNotify.copyOf(sentOf(closeNotify)))
                    }
                }
                ClientSocket.connect(listener.localPort, "127.0.0.1", TransportConfig.tlsInsecure()) { client ->
                    val read = client.readBuffer(10.seconds)
                    assertEquals(1, read.remaining())
                    assertEquals(DATA, read.readByte())
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private class Peer(
        private val engine: SSLEngine,
        private val socket: Socket,
    ) {
        private val incoming = ByteBuffer.allocate(64 * 1024).apply { flip() }

        fun seal(plain: ByteArray): ByteArray {
            val record = ByteBuffer.allocate(engine.session.packetBufferSize)
            engine.wrap(ByteBuffer.wrap(plain), record)
            return record.array().copyOf(record.position())
        }

        fun handshake() {
            engine.beginHandshake()
            while (true) {
                when (engine.handshakeStatus) {
                    SSLEngineResult.HandshakeStatus.NEED_WRAP -> socket.getOutputStream().write(seal(ByteArray(0)))
                    SSLEngineResult.HandshakeStatus.NEED_TASK -> engine.delegatedTask.run()
                    SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> open()
                    else -> return
                }
            }
        }

        private fun open() {
            val none = ByteBuffer.allocate(engine.session.applicationBufferSize)
            if (engine.unwrap(incoming, none).status != SSLEngineResult.Status.BUFFER_UNDERFLOW) return
            incoming.compact()
            val count = socket.getInputStream().read(incoming.array(), incoming.position(), incoming.remaining())
            check(count > 0) { "the client ended the handshake" }
            incoming.position(incoming.position() + count)
            incoming.flip()
        }
    }

    private companion object {
        const val DATA: Byte = 0x5A

        /** Less than a record's header. */
        const val CUT_OFF = 3
    }
}
