@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * RFC 8996: a client of ours speaks TLS 1.2 or newer, on every platform's own TLS library, with the floor stated to it
 * ([clientMinimumTlsVersion]) and not left to its default. The peer is scripted: it answers the ClientHello with a ServerHello that
 * settles on TLS 1.1, as a server that offers less than 1.2 would. The dial ends in a typed TLS failure, never in a connection.
 */
class TlsMinimumVersionTests {
    private val config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)

    @Test
    fun aServerThatSettlesOnTls11IsRefused() = aServerThatSettlesOn(0x0302)

    @Test
    fun aServerThatSettlesOnTls10IsRefused() = aServerThatSettlesOn(0x0301)

    private fun aServerThatSettlesOn(version: Int) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val listener = TcpListener.bindLoopback(0, config).orReturn { error("not bound: $it") }
            coroutineScope {
                val serving =
                    launch(Dispatchers.Default) {
                        listener.serve {
                            // The whole ClientHello first: then the answer is to something, not to nothing.
                            var record = ByteArray(0)
                            while (record.size < HEADER || record.size < HEADER + u16(record, 3)) {
                                record += chunk() ?: return@serve
                            }
                            writeAll(BufferFactory.Default.wrap(serverHelloAt(version)))
                            // Keep the connection open: the client's refusal is its own, not an end of ours.
                            while (chunk() != null) Unit
                        }
                    }
                val client = TcpConnection.allocate(TcpConfig.client(config, tls = TlsConfig.Insecure))
                try {
                    // A typed TLS failure, not a connection and not a bare timeout: whatever alert the library chose to answer with.
                    assertFailsWithFailure<TransportFailure.Tls>("a server that settles on TLS 0x${version.toString(16)}") {
                        client.open(Dial("127.0.0.1", listener.port.number))
                    }
                } finally {
                    client.close()
                }
                serving.cancelAndJoin()
            }
            listener.stopAccepting()
        }

    /** A ServerHello record (RFC 5246 section 7.4.1.3) whose version, in the record and in the message, is [version]; no extensions. */
    private fun serverHelloAt(version: Int): ByteArray {
        val body =
            u16(version) + ByteArray(32) { it.toByte() } + byteArrayOf(0) + // random, empty session id
                byteArrayOf(0xc0.toByte(), 0x2f, 0) // TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256, no compression
        val message = byteArrayOf(2, 0, 0, body.size.toByte()) + body
        return byteArrayOf(22) + u16(version) + u16(message.size) + message
    }

    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())

    private fun u16(
        bytes: ByteArray,
        at: Int,
    ): Int = ((bytes[at].toInt() and 0xff) shl 8) or (bytes[at + 1].toInt() and 0xff)

    private suspend fun TcpConnection.chunk(): ByteArray? {
        val bytes = read(Deadline.Within(20.seconds)) { copy() }.fold({ it }, { return null })
        return bytes.readByteArray(bytes.remaining()).also { bytes.freeIfNeeded() }
    }

    private companion object {
        const val HEADER = 5
    }
}
