@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.testsuite.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.writeText
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramNegotiation
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.trust.QuicCertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Shared end-to-end test suite for unreliable datagrams (RFC 9221), on [QuicConnection.datagrams]. Each platform extends
 * it with a [testTlsConfig]; the bodies run real encrypted datagrams over loopback UDP, guaranteeing parity across JVM,
 * Android, Linux and Apple.
 *
 * A single datagram over loopback with no impairment does not drop, so the round-trip assertions are deterministic. The
 * one delay is the resend interval of [datagramRoundTrip]'s bounded resend-until-echoed loop: RFC 9221 datagrams are
 * genuinely droppable, so the resend IS the retry.
 */
abstract class QuicDatagramTestSuite {
    abstract fun testTlsConfig(): QuicTlsConfig

    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    /** Datagrams disabled — the default. */
    private val noDgramOptions =
        QuicClientOptions.Default
            .withCertificateCheck(
                QuicCertificateCheck.Skipped,
            ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    /** Datagrams enabled on both ends. */
    private val dgramOptions = noDgramOptions.withDatagrams(DatagramSupport.Enabled())

    @Test
    fun datagramRoundTrip() =
        // Budget covers several withLiveQuicConnection attempts: on a virtualized macOS loopback a connection can come
        // up datagram-WEDGED (it handshakes, but its datagrams silently pass no bytes for its whole life). The resend
        // loop cannot recover a wedged connection — only a FRESH one can — so the round trip is the liveness probe.
        runQuicTest(timeout = 50.seconds) {
            wrapTestBody {
                withListener(testTlsConfig(), dgramOptions) { listener ->
                    // Server: echo every datagram on EACH connection (a retry below opens a fresh one).
                    val serving =
                        launch {
                            listener.serve {
                                val connection = this
                                val datagrams = connection.negotiated()
                                datagrams.receiveEach { datagrams.send(it.unguarded()) }
                            }
                        }
                    var roundTripped = ""
                    try {
                        withLiveQuicConnection(
                            "localhost",
                            listener.port.number,
                            dgramOptions,
                            timeout = 10.seconds,
                            reason = "datagram round-trip never completed (connection came up datagram-wedged)",
                        ) { connection, confirmLive ->
                            // Resend until echoed — the echo IS the ack. A HEALTHY connection echoes within a resend or
                            // two; a WEDGED one never does, so on timeout it is abandoned for a fresh connection.
                            val echoed = CompletableDeferred<String>()
                            coroutineScope {
                                val resender =
                                    launch {
                                        while (isActive && !echoed.isCompleted) {
                                            val out = nativeText("hello dgram")
                                            try {
                                                connection.negotiated().send(out)
                                            } finally {
                                                out.freeIfNeeded()
                                            }
                                            delay(250)
                                        }
                                    }
                                try {
                                    withTimeoutOrNull(4.seconds.scaled) {
                                        val received =
                                            connection.negotiated().receive { it.payload.readString(it.payload.remaining) }
                                        echoed.complete(assertIs<DatagramReceipt.Received<String>>(received).value)
                                    }
                                } finally {
                                    resender.cancel()
                                }
                            }
                            if (!echoed.isCompleted) retryConnection("no datagram echoed")
                            confirmLive()
                            roundTripped = echoed.getCompleted()
                        }
                        assertEquals("hello dgram", roundTripped)
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /**
     * A datagram send takes a payload of any memory: the send queue holds a copy. A heap payload from
     * `BufferFactory.managed()` (asserted to have no native memory) is sent, consumed, and echoed back intact.
     */
    @Test
    fun sendTakesABufferOfAnyMemory() =
        runQuicTest(timeout = 30.seconds) {
            wrapTestBody {
                withListener(testTlsConfig(), dgramOptions) { listener ->
                    val serving =
                        launch {
                            listener.serve {
                                val connection = this
                                val datagrams = connection.negotiated()
                                datagrams.receiveEach { datagrams.send(it.unguarded()) }
                            }
                        }
                    try {
                        withConnection("localhost", listener.port.number, dgramOptions, timeout = 10.seconds) { connection ->
                            val heap = BufferFactory.managed().allocate(4.bytes)
                            try {
                                heap.writeText("heap", Utf8.Strict)
                                heap.resetForRead()
                                assertTrue(
                                    heap.nativeMemoryAccess == null,
                                    "precondition: BufferFactory.managed() must allocate without native memory here",
                                )
                                assertEquals<DatagramSend>(DatagramSend.Sent, connection.negotiated().send(heap))
                            } finally {
                                heap.freeIfNeeded()
                            }
                            val echoed = connection.negotiated().receive { it.payload.readString(it.payload.remaining) }
                            assertEquals(
                                "heap",
                                assertIs<DatagramReceipt.Received<String>>(echoed).value,
                                "the heap payload arrived intact",
                            )
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    @Test
    fun datagramsDisabledByDefault() =
        runQuicTest {
            wrapTestBody {
                withListener(testTlsConfig(), noDgramOptions) { listener ->
                    val serving = launch { listener.serve { awaitEnd() } }
                    try {
                        withConnection("localhost", listener.port.number, noDgramOptions, timeout = 10.seconds) { connection ->
                            assertEquals<DatagramNegotiation>(
                                DatagramNegotiation.NotNegotiated,
                                connection.datagrams,
                                "neither end enabled datagrams: there is no endpoint to send on or receive from",
                            )
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /** A client that enabled datagrams against a server that did not (so sent no `max_datagram_frame_size`, RFC 9221 section 3) has none either. */
    @Test
    fun datagramsNotNegotiatedWhenThePeerSendsNoParameter() =
        runQuicTest {
            wrapTestBody {
                withListener(testTlsConfig(), noDgramOptions) { listener ->
                    val serving = launch { listener.serve { awaitEnd() } }
                    try {
                        withConnection("localhost", listener.port.number, dgramOptions, timeout = 10.seconds) { connection ->
                            assertEquals<DatagramNegotiation>(
                                DatagramNegotiation.NotNegotiated,
                                connection.datagrams,
                                "the client advertised datagrams and the server did not",
                            )
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /** A server that enabled datagrams against a client that did not has none on its side of the connection either. */
    @Test
    fun datagramsNotNegotiatedOnTheServerWhenTheClientSendsNoParameter() =
        runQuicTest {
            wrapTestBody {
                withListener(testTlsConfig(), dgramOptions) { listener ->
                    val served = CompletableDeferred<DatagramNegotiation>()
                    val serving =
                        launch {
                            listener.serve {
                                served.complete(datagrams)
                                awaitEnd()
                            }
                        }
                    try {
                        withConnection("localhost", listener.port.number, noDgramOptions, timeout = 10.seconds) {
                            assertEquals<DatagramNegotiation>(
                                DatagramNegotiation.NotNegotiated,
                                assertNotNull(withTimeoutOrNull(10.seconds.scaled) { served.await() }),
                                "the server advertised datagrams and the client did not",
                            )
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /** Both ends enabled datagrams: each is negotiated, with room for a datagram. */
    @Test
    fun datagramsNegotiatedWhenBothEndsEnableThem() =
        runQuicTest {
            wrapTestBody {
                withListener(testTlsConfig(), dgramOptions) { listener ->
                    val served = CompletableDeferred<DatagramNegotiation>()
                    val serving =
                        launch {
                            listener.serve {
                                served.complete(datagrams)
                                awaitEnd()
                            }
                        }
                    try {
                        withConnection("localhost", listener.port.number, dgramOptions, timeout = 10.seconds) { connection ->
                            for (answer in listOf(
                                connection.datagrams,
                                assertNotNull(withTimeoutOrNull(10.seconds.scaled) { served.await() }),
                            )) {
                                assertTrue(
                                    assertIs<DatagramNegotiation.Negotiated>(answer).datagrams.maxPayload.inWholeBytes > 0,
                                    "a negotiated connection has room for a datagram",
                                )
                            }
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /**
     * A datagram larger than one packet carries is refused as `Dropped.TooBig`; [Datagrams.maxPayload] names the largest that
     * fits; one byte over that is refused the same way, and exactly that many is sent. The server holds each connection
     * until the client closes it, so the refusal is never a closed connection's.
     */
    @Test
    fun datagramTooLargeThrows() =
        runQuicTest {
            wrapTestBody {
                withListener(testTlsConfig(), dgramOptions) { listener ->
                    val serving = launch { listener.serve { negotiated().receiveEach { _ -> } } }
                    try {
                        withConnection("localhost", listener.port.number, dgramOptions, timeout = 10.seconds) { connection ->
                            assertEquals<DatagramSend>(DatagramSend.Dropped.TooBig, sendZeros(connection, OVERSIZED))
                            val max = connection.negotiated().maxPayload
                            assertTrue(max.inWholeBytes in 1 until OVERSIZED, "the largest datagram is positive and below $OVERSIZED: $max")
                            assertEquals<DatagramSend>(
                                DatagramSend.Dropped.TooBig,
                                sendZeros(connection, (max + 1.bytes).toIntOrThrow()),
                                "one byte over the largest",
                            )
                            assertEquals<DatagramSend>(
                                DatagramSend.Sent,
                                sendZeros(connection, max.toIntOrThrow()),
                                "exactly the largest is sent",
                            )
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /** The connection's datagram endpoint, which a test that sends or receives requires: the peer agreed to them. */
    private fun QuicConnection.negotiated(): Datagrams.OnePeer = assertIs<DatagramNegotiation.Negotiated>(datagrams).datagrams

    /** Sends a datagram of [size] zero bytes and answers what the send came to. */
    private fun sendZeros(
        connection: QuicConnection,
        size: Int,
    ): DatagramSend {
        val out: PlatformBuffer = BufferFactory.deterministic().allocate(size.bytes)
        return try {
            repeat(size) { out.writeByte(0) }
            out.resetForRead()
            connection.negotiated().send(out)
        } finally {
            out.freeIfNeeded()
        }
    }

    private companion object {
        /** Far above any path's datagram room: a UDP payload never exceeds 64 KiB. */
        const val OVERSIZED = 65_536
    }
}
