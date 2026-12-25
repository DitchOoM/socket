@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Rows drawn from BoringSSL's BoGo suite (tcp/bogo, `ledger-*.txt`): what our TLS server puts on the wire for a first flight that
 * breaks a rule of RFC 8446 / 5246, with a raw TCP peer that writes bytes and reads what the server answers. Nothing here depends
 * on a TLS library's choice among legal alerts: each row holds the one alert the RFC names, or that no handshake answer comes.
 * Where a platform's own library answers otherwise ([TlsServerEngine]) the row holds exactly that: an answer that changes is seen.
 * Every row runs on every platform that terminates TLS (`withTlsServer` records the others as skipped).
 */
class TlsServerWireRowsTests {
    private companion object {
        const val HANDSHAKE = 22
        const val ALERT = 21
        const val UNEXPECTED_MESSAGE = 10
        const val RECORD_OVERFLOW = 22
        const val PROTOCOL_VERSION = 70
        val TIMEOUT = 5.seconds
        const val DECODE_ERROR = 50
        const val INTERNAL_ERROR = 80
        const val HANDSHAKE_FAILURE = 40
    }

    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())

    private fun u24(v: Int) = byteArrayOf((v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

    private fun record(
        type: Int,
        version: Int,
        body: ByteArray,
    ) = byteArrayOf(type.toByte()) + u16(version) + u16(body.size) + body

    /** A TLS 1.2 ClientHello message (handshake header included) offering ECDHE with AES-GCM and the extensions a server needs. */
    private fun clientHello(
        clientVersion: Int = 0x0303,
        trailing: ByteArray = ByteArray(0),
    ): ByteArray {
        val extensions =
            byteArrayOf(0x00, 0x0a, 0x00, 0x04, 0x00, 0x02, 0x00, 0x17) + // supported_groups: secp256r1
                byteArrayOf(0x00, 0x0d, 0x00, 0x08, 0x00, 0x06, 0x04, 0x03, 0x04, 0x01, 0x08, 0x04) + // signature_algorithms
                byteArrayOf(0x00, 0x0b, 0x00, 0x02, 0x01, 0x00) // ec_point_formats: uncompressed
        val body =
            u16(clientVersion) + ByteArray(32) { it.toByte() } + byteArrayOf(0) + // random, empty session id
                u16(4) + byteArrayOf(0xc0.toByte(), 0x2b, 0xc0.toByte(), 0x2f) + byteArrayOf(1, 0) + // ECDHE, AES-128-GCM
                u16(extensions.size) + extensions + trailing
        return byteArrayOf(1) + u24(body.size) + body
    }

    /** Writes [bytes], then reads until the server's first record is whole, or it ends, or [TIMEOUT]; answers what the server sent. */
    private suspend fun answerTo(
        port: Int,
        bytes: ByteArray,
        finish: Boolean = false,
    ): ByteArray {
        val peer =
            TcpConnection
                .connect(Dial("127.0.0.1", port), TransportConfig.Default)
                .orReturn { error("no connection: $it") }
        try {
            peer.writeAll(BufferFactory.Default.wrap(bytes))
            if (finish) peer.closeWriteIfPossible()
            val heard = ArrayList<Byte>()
            while (heard.size < 5 || heard.size < 5 + ((heard[3].toInt() and 0xff) shl 8) + (heard[4].toInt() and 0xff)) {
                val chunk = peer.read(Deadline.Within(TIMEOUT)) { copy() }.fold({ it }, { return heard.toByteArray() })
                heard += chunk.readByteArray(chunk.remaining()).toList()
            }
            return heard.toByteArray()
        } finally {
            peer.close()
        }
    }

    private fun alertOf(heard: ByteArray): Int? =
        if (heard.size >= 7 && (heard[0].toInt() and 0xff) == ALERT && heard[5].toInt() == 2) heard[6].toInt() and 0xff else null

    private fun firstRecordType(heard: ByteArray): Int? = heard.firstOrNull()?.let { it.toInt() and 0xff }

    private fun row(block: suspend (port: Int) -> Unit) =
        runTestNoTimeSkipping(timeout = 60.seconds) { withTlsServer(TlsServerWireRowsTests::class) { port -> block(port) } }

    /** The control: a well-formed hello is answered with handshake records. */
    @Test
    fun aWellFormedClientHelloIsAnsweredWithHandshakeRecords() =
        row { port ->
            assertEquals(HANDSHAKE, firstRecordType(answerTo(port, record(HANDSHAKE, 0x0301, clientHello())).also { }), "ServerHello")
        }

    /** RFC 8446 5.1: a hello split over several records is one message (BoGo `SplitHandshakeRecords`-style fragmentation). */
    @Test
    fun aClientHelloSplitOverThreeRecordsIsOneHello() =
        row { port ->
            val hello = clientHello()
            val a = hello.copyOfRange(0, 10)
            val b = hello.copyOfRange(10, 60)
            val c = hello.copyOfRange(60, hello.size)
            val flight = record(HANDSHAKE, 0x0301, a) + record(HANDSHAKE, 0x0301, b) + record(HANDSHAKE, 0x0301, c)
            assertEquals(HANDSHAKE, firstRecordType(answerTo(port, flight)))
        }

    /** The same, every byte of the hello in a record of its own. */
    @Test
    fun aClientHelloInOneByteRecordsIsOneHello() =
        row { port ->
            val flight = clientHello().fold(ByteArray(0)) { acc, byte -> acc + record(HANDSHAKE, 0x0301, byteArrayOf(byte)) }
            assertEquals(HANDSHAKE, firstRecordType(answerTo(port, flight)))
        }

    /** JSSE takes a first record of another type for a protocol that is not TLS, and its engine makes internal_error of that (SSLEngineInputRecord). */
    private val anotherContentFirst = if (tlsServerEngine == TlsServerEngine.Jsse) INTERNAL_ERROR else UNEXPECTED_MESSAGE

    /** RFC 8446 5: application data before the handshake is an unexpected_message. */
    @Test
    fun applicationDataBeforeAnyHandshakeIsUnexpectedMessage() =
        row { port -> assertEquals(anotherContentFirst, alertOf(answerTo(port, record(23, 0x0303, ByteArray(5))))) }

    /** RFC 8446 5: a change_cipher_spec first is an unexpected_message. */
    @Test
    fun aChangeCipherSpecFirstIsUnexpectedMessage() =
        row { port -> assertEquals(anotherContentFirst, alertOf(answerTo(port, record(20, 0x0303, byteArrayOf(1))))) }

    /**
     * RFC 8446 5.1 and RFC 5246 6.2.1: a record longer than 2^14 + 2048 is record_overflow, before its body is read. JSSE takes records of
     * twice that (SSLRecord.maxLargeRecordSize) and waits for the rest: here the peer's end comes, and it says nothing.
     */
    @Test
    fun aRecordLongerThanTheLimitIsRecordOverflow() =
        row { port ->
            val heard = answerTo(port, byteArrayOf(HANDSHAKE.toByte()) + u16(0x0303) + u16(0x4801), finish = true)
            if (tlsServerEngine == TlsServerEngine.Jsse) assertEquals(0, heard.size) else assertEquals(RECORD_OVERFLOW, alertOf(heard))
        }

    /** RFC 8446 4.1.2 and RFC 5246 7.4.1.2: a client that can speak SSL 3.0 only gets protocol_version; Node's OpenSSL says handshake_failure. */
    @Test
    fun aClientHelloOfSsl30IsProtocolVersion() =
        row { port ->
            assertEquals(
                if (tlsServerEngine == TlsServerEngine.OpenSsl) {
                    HANDSHAKE_FAILURE
                } else {
                    PROTOCOL_VERSION
                },
                alertOf(answerTo(port, record(HANDSHAKE, 0x0300, clientHello(clientVersion = 0x0300)))),
            )
        }

    /** RFC 8446 4.1.2: bytes left in a hello after its extensions are a decode_error. JSSE does not look for them, and goes on with the handshake. */
    @Test
    fun aClientHelloWithBytesLeftInItIsDecodeError() =
        row { port ->
            val heard = answerTo(port, record(HANDSHAKE, 0x0301, clientHello(trailing = byteArrayOf(1, 2, 3, 4))))
            if (tlsServerEngine == TlsServerEngine.Jsse) {
                assertEquals(HANDSHAKE, firstRecordType(heard))
            } else {
                assertEquals(DECODE_ERROR, alertOf(heard))
            }
        }

    /** A close_notify first and then nothing: the server answers no handshake. */
    @Test
    fun aCloseNotifyFirstIsAnsweredWithNoHandshake() =
        row { port ->
            val heard = answerTo(port, record(ALERT, 0x0303, byteArrayOf(1, 0)))
            assertTrue(firstRecordType(heard) != HANDSHAKE, "the server began a handshake for a peer that said goodbye")
        }

    /** A hello cut at byte 20 and then FIN: no ServerHello, and the connection ends. */
    @Test
    fun aClientHelloCutShortAndEndedIsAnsweredWithNoHandshake() =
        row { port ->
            val cut = record(HANDSHAKE, 0x0301, clientHello()).copyOfRange(0, 20)
            val heard = answerTo(port, cut, finish = true)
            assertTrue(firstRecordType(heard) != HANDSHAKE, "the server answered a hello that never finished")
        }
}
