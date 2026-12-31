@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicPeerViolated
import com.ditchoom.quic.QuicViolation
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.core.inject.PacketInjector
import com.ditchoom.quic.quiche.core.inject.QuicWire
import com.ditchoom.quic.quiche.core.testing.filesByName
import com.ditchoom.quic.quiche.core.testing.scratchDirectory
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** The client's quiche writes its TLS secrets to [path], which the injector reads. */
internal class KeyLogging(
    private val inner: QuicheApi,
    private val path: String,
) : QuicheApi by inner {
    override fun configNew(version: Int): QuicheConfig = inner.configNew(version).also { inner.configLogKeys(it) }

    override fun connect(
        serverNameAddr: Long,
        serverNameLen: Int,
        scidAddr: Long,
        scidLen: Int,
        localAddr: Long,
        localAddrLen: Int,
        peerAddr: Long,
        peerAddrLen: Int,
        config: QuicheConfig,
    ): QuicheConn =
        inner
            .connect(serverNameAddr, serverNameLen, scidAddr, scidLen, localAddr, localAddrLen, peerAddr, peerAddrLen, config)
            .also { check(inner.connSetKeylogPath(it, path)) { "keylog path refused" } }
}

/**
 * A peer that breaks the protocol on a real connection: a real core client and server on virtual time, the client's 1-RTT
 * packet rewritten in flight by the packet injector (sealed with the client's own keys, so the server reads it as meant),
 * quiche closing the server's connection with a transport error, and the observer on that connection told one
 * [QuicPeerViolated] with the code quiche closed with. The unit test of the fact is in [QuicViolationReportTests]; this is the wiring.
 */
class QuicViolationEndToEndTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    /** Runs one server whose observer is told what [edit] makes of the client's first 1-RTT packet after the handshake. */
    private fun violatedBy(
        edit: PacketInjector.Edit?,
        client: (suspend CoroutineScope.(VirtualPair) -> Unit)? = null,
    ): List<Observed> {
        val dir = scratchDirectory("quic-violation-e2e")
        val keyLog = "client.keys"
        val seen = ArrayList<Observed>()
        VirtualPair.with(options, clientApi = { KeyLogging(it, "$dir/$keyLog") }) { pair ->
            val served = pair.accept()
            val on = Watch.of(Observer { seen += it }, DrainStart { it.drain() })
            assertIs<Watch.On>(on)
            served.edge.watch.observe(on, Where.Link("quic#server"), BufferPool.io, TestTimeSource())
            val first =
                pair.sent
                    .first { it.from == End.Client }
                    .bytes
            val injector = PacketInjector(listOf(first), QUIC_ISSUED_CONN_ID_LEN) { filesByName(dir)[keyLog].orEmpty() }
            if (edit != null) {
                pair.forge = { end, bytes ->
                    // The first short-header packet the client writes from now on is the peer's break; later ones are left alone.
                    if (end == End.Client && (bytes[0].toInt() and 0x80) == 0) {
                        pair.forge = null
                        injector.reseal(bytes, PacketInjector.Level.OneRtt, edit)
                    } else {
                        bytes
                    }
                }
            }
            if (client != null) {
                client(pair)
            } else {
                val bidi =
                    pair.client.connection.halves
                        .openBidirectional()
                launch { CoreStream(bidi).writeAvailable(ping(), 1.seconds) }
            }
            pair.runUntil { served.end() is EdgeEnd.Ended }
            pair.runFor(1.seconds)
        }
        return seen
    }

    /** Native memory: the engine reads a write's address, and `BufferFactory.deterministic()` on Linux Kotlin/Native is a heap buffer. */
    private fun ping() =
        BufferFactory.deterministic().allocate(4.bytes).apply {
            repeat(4) { writeByte(it.toByte()) }
            resetForRead()
        }

    @Test
    fun reservedBitsInAShortPacketCloseTheConnectionWithProtocolViolationAndTheObserverIsTold() {
        val seen = violatedBy(PacketInjector.Edit(reservedBits = 3))
        val fact = assertIs<QuicPeerViolated>(seen.single { it is QuicPeerViolated })
        assertEquals(0xAL, assertIs<QuicViolation.EngineClosed>(fact.violation).transportErrorCode)
        assertEquals(0xAL, fact.violation.code.wire)
        assertEquals(Level.Problem, fact.level)
    }

    @Test
    fun aFrameCutShortCloseTheConnectionWithFrameEncodingErrorAndTheObserverIsToldThatCode() {
        val cutShort = { _: ByteArray -> QuicWire.padding(32) + QuicWire.streamCutShort(0, promised = 100, carried = 3) }
        val seen = violatedBy(PacketInjector.Edit(payload = cutShort))
        val fact = assertIs<QuicPeerViolated>(seen.single { it is QuicPeerViolated })
        assertEquals(0x7L, assertIs<QuicViolation.EngineClosed>(fact.violation).transportErrorCode)
    }

    /**
     * A peer that leaves out every second octet of a stream meets our limit of pieces that wait: the observer is told it was the peer, with
     * INTERNAL_ERROR (no rule of the protocol is broken), and what another stream had received before is still read.
     *
     * Red against a quiche built without `0127-received-pieces-are-bounded.patch`: the connection stays open.
     */
    @Test
    fun aStreamWithTooManyGapsClosesTheConnectionOverThePeerAndAnotherStreamsDataIsStillRead() {
        val dir = scratchDirectory("quic-gaps-e2e")
        val keyLog = "client.keys"
        val seen = ArrayList<Observed>()
        VirtualPair.with(options, clientApi = { KeyLogging(it, "$dir/$keyLog") }) { pair ->
            val served = pair.accept()
            val on = Watch.of(Observer { seen += it }, DrainStart { it.drain() })
            assertIs<Watch.On>(on)
            served.edge.watch.observe(on, Where.Link("quic#server"), BufferPool.io, TestTimeSource())
            val first = pair.sent.first { it.from == End.Client }.bytes
            val injector = PacketInjector(listOf(first), QUIC_ISSUED_CONN_ID_LEN) { filesByName(dir)[keyLog].orEmpty() }

            val whole = pair.client.connection.openStream()
            launch { whole.writeAvailable(ping(), 1.seconds) }
            pair.runFor(1.seconds)
            val received = served.acceptStream()

            // Each packet that carries more of the second stream brings 150 octets of it instead, every second one left out.
            val gappy = pair.client.connection.openStream()
            var next = 1L
            pair.forge = { end, bytes ->
                if (end == End.Client && (bytes[0].toInt() and 0x80) == 0) {
                    val pieces = { _: ByteArray ->
                        (0 until 150).fold(ByteArray(0)) { all, n ->
                            all + QuicWire.stream(gappy.streamId.id, next + 2 * n, byteArrayOf(1))
                        }
                    }
                    injector.reseal(bytes, PacketInjector.Level.OneRtt, PacketInjector.Edit(payload = pieces)).also { next += 300 }
                } else {
                    bytes
                }
            }
            repeat(5) {
                launch { runCatching { gappy.writeAvailable(ping(), 1.seconds) } }
                pair.runFor(100.milliseconds)
            }
            pair.runUntil { served.end() is EdgeEnd.Ended }

            var got = -1
            launch {
                val read = received.read(1.seconds)
                got = read.bufferOrNull()?.remaining() ?: -2
                read.bufferOrNull()?.freeIfNeeded()
            }
            pair.runUntil { got != -1 }
            assertEquals(4, got, "what the other stream had received")
        }
        val fact = assertIs<QuicPeerViolated>(seen.single { it is QuicPeerViolated })
        assertEquals(QuicError.InternalError.code, assertIs<QuicViolation.EngineClosed>(fact.violation).transportErrorCode)
    }

    @Test
    fun aPeerThatBreaksNothingIsReportedNothing() {
        val seen =
            violatedBy(null) { pair ->
                launch {
                    pair.client.connection
                        .public()
                        .abort(QuicAppErrorCode(0))
                }
            }
        assertTrue(seen.none { it is QuicPeerViolated }, "told of a violation nobody committed: $seen")
    }
}
