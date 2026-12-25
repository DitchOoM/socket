package com.ditchoom.tcp

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals

/** [ServerFlight] over flights written by hand, each fed whole and a byte at a time. */
class ServerFlightTests {
    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())

    private fun record(
        type: Int,
        body: ByteArray,
    ) = byteArrayOf(type.toByte(), 3, 3) + u16(body.size) + body

    private fun message(
        type: Int,
        body: ByteArray,
    ) = byteArrayOf(type.toByte(), 0) + u16(body.size) + body

    private fun extension(
        type: Int,
        body: ByteArray,
    ) = u16(type) + u16(body.size) + body

    private val random = ByteArray(32) { it.toByte() }
    private val tls13 = extension(43, u16(0x0304))
    private val preShared = extension(41, u16(0))
    private val keyShare = extension(51, ByteArray(36) { 41 })
    private val retryRandom =
        "cf21ad74e59a6111be1d8c021e65b891c2a211167abb8c5e079e09e2c8a8339c".chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun hello(
        vararg extensions: ByteArray,
        random: ByteArray = this.random,
        sessionId: ByteArray = ByteArray(32) { 43 },
    ): ByteArray {
        val all = extensions.fold(ByteArray(0)) { a, b -> a + b }
        return message(
            2,
            u16(0x0303) + random + byteArrayOf(sessionId.size.toByte()) + sessionId + u16(0x1301) + byteArrayOf(0) + u16(all.size) + all,
        )
    }

    private fun said(
        flight: ByteArray,
        piece: Int,
    ): SessionOnTheWire {
        val watch = ServerFlight()
        val bytes = ByteBuffer.wrap(flight)
        for (from in flight.indices step piece) watch.passes(bytes, from, minOf(from + piece, flight.size))
        assertEquals(0, bytes.position(), "it only looks")
        return watch.session
    }

    private fun assertSaid(
        expected: SessionOnTheWire,
        flight: ByteArray,
        what: String,
    ) = listOf(flight.size, 1, 7).forEach { piece -> assertEquals(expected, said(flight, piece), "$what, in pieces of $piece") }

    private val ccs = record(20, byteArrayOf(1))
    private val sealed = record(23, ByteArray(40) { 41 })

    @Test
    fun aTls13ServerThatTookTheTicketSaysSoInItsHello() {
        assertSaid(SessionOnTheWire.Resumed, record(22, hello(tls13, keyShare, preShared)) + ccs + sealed, "pre_shared_key last")
        assertSaid(SessionOnTheWire.Resumed, record(22, hello(preShared, keyShare, tls13)) + sealed, "pre_shared_key first")
        assertSaid(SessionOnTheWire.New, record(22, hello(keyShare, tls13)) + ccs + sealed, "none, though its bytes are elsewhere")
    }

    /** A HelloRetryRequest is a ServerHello by its type and settles nothing, nor does the change_cipher_spec behind it. */
    @Test
    fun aHelloRetryRequestIsNotTheAnswer() {
        val retry = record(22, hello(tls13, extension(51, u16(23)), random = retryRandom)) + ccs
        assertSaid(SessionOnTheWire.NotSeen, retry, "the retry alone")
        assertSaid(SessionOnTheWire.Resumed, retry + record(22, hello(tls13, keyShare, preShared)), "then a hello that took the ticket")
        assertSaid(SessionOnTheWire.New, retry + record(22, hello(tls13, keyShare)), "then one that did not")
    }

    /** TLS 1.2: what follows the hello says it, in the hello's record or in one of its own; the session id does not. */
    @Test
    fun aTls12ServerSaysSoByWhatFollowsItsHello() {
        val ems = extension(23, ByteArray(0))
        for (sessionId in listOf(ByteArray(0), ByteArray(32) { 1 })) {
            val hello = hello(ems, sessionId = sessionId)
            assertSaid(SessionOnTheWire.NotSeen, record(22, hello), "the hello alone")
            assertSaid(SessionOnTheWire.New, record(22, hello) + record(22, message(11, ByteArray(9))), "a certificate")
            assertSaid(SessionOnTheWire.New, record(22, hello + message(11, ByteArray(9))), "a certificate in the same record")
            assertSaid(SessionOnTheWire.Resumed, record(22, hello) + ccs, "change_cipher_spec")
            assertSaid(SessionOnTheWire.Resumed, record(22, hello + message(4, ByteArray(9))) + ccs, "a new ticket")
        }
    }

    /** One message over several records (RFC 8446 section 5.1), a hello with no extensions at all, and messages of no bytes. */
    @Test
    fun aHelloCutIntoRecordsIsOneHello() {
        val hello = hello(tls13, keyShare, preShared)
        val cut = hello.toList().chunked(11).fold(ByteArray(0)) { all, part -> all + record(22, part.toByteArray()) }
        assertSaid(SessionOnTheWire.Resumed, cut, "eleven bytes a record")
        val bare = message(2, u16(0x0303) + random + byteArrayOf(0) + u16(0xc02f) + byteArrayOf(0))
        assertSaid(SessionOnTheWire.New, record(22, bare) + record(22, message(11, ByteArray(3))), "no extensions")
        assertSaid(
            SessionOnTheWire.New,
            record(22, message(0, ByteArray(0)) + bare + message(14, ByteArray(0))),
            "empty messages around it",
        )
    }
}
