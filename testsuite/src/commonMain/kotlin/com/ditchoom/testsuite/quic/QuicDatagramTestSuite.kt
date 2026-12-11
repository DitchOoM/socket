package com.ditchoom.testsuite.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.readString
import com.ditchoom.buffer.writeText
import com.ditchoom.quic.DatagramReceive
import com.ditchoom.quic.DatagramSend
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.Gone
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.receive
import com.ditchoom.quic.receiveEach
import com.ditchoom.quic.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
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
        QuicOptions.Default.withPeerVerification(PeerVerification.Skipped).withIdleTimeout(IdleTimeout.After(10.seconds))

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
                                connection.datagrams.receiveEach { payload -> connection.datagrams.send(payload) }
                            }
                        }
                    var roundTripped = ""
                    try {
                        withLiveQuicConnection(
                            "localhost",
                            listener.port,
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
                                                connection.datagrams.send(out)
                                            } finally {
                                                out.freeIfNeeded()
                                            }
                                            delay(250)
                                        }
                                    }
                                try {
                                    withTimeoutOrNull(4.seconds.scaled) {
                                        val received =
                                            connection.datagrams.receive { batch ->
                                                batch[0].readString(batch[0].remaining())
                                            }
                                        echoed.complete(assertIs<DatagramReceive.Batch<String>>(received).value)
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
                                connection.datagrams.receiveEach { payload -> connection.datagrams.send(payload) }
                            }
                        }
                    try {
                        withConnection("localhost", listener.port, dgramOptions, timeout = 10.seconds) { connection ->
                            val heap = BufferFactory.managed().allocate(4.bytes)
                            try {
                                heap.writeText("heap", Utf8.Strict)
                                heap.resetForRead()
                                assertTrue(
                                    heap.nativeMemoryAccess == null,
                                    "precondition: BufferFactory.managed() must allocate without native memory here",
                                )
                                assertEquals<DatagramSend>(DatagramSend.Sent, connection.datagrams.send(heap))
                            } finally {
                                heap.freeIfNeeded()
                            }
                            val echoed = connection.datagrams.receive { batch -> batch[0].readString(batch[0].remaining()) }
                            assertEquals("heap", assertIs<DatagramReceive.Batch<String>>(echoed).value, "the heap payload arrived intact")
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
                        withConnection("localhost", listener.port, noDgramOptions, timeout = 10.seconds) { connection ->
                            val buf = BufferFactory.deterministic().allocate(4.bytes)
                            try {
                                buf.writeInt(1)
                                buf.resetForRead()
                                assertEquals<DatagramSend>(
                                    Gone.NotNegotiated,
                                    connection.datagrams.send(buf),
                                    "datagrams are not enabled on this connection",
                                )
                            } finally {
                                buf.freeIfNeeded()
                            }
                            assertEquals<DatagramReceive<Unit>>(
                                DatagramReceive.NotReceived.Unavailable.NotNegotiated,
                                connection.datagrams.receive { },
                                "no datagram arrives on a connection without them",
                            )
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /**
     * A datagram larger than one packet carries is refused as [NeverThis.TooLarge] naming the largest that
     * fits; one byte over that is refused the same way, and exactly that many is sent. The server holds each connection
     * until the client closes it, so the refusal is never a closed connection's.
     */
    @Test
    fun datagramTooLargeThrows() =
        runQuicTest {
            wrapTestBody {
                withListener(testTlsConfig(), dgramOptions) { listener ->
                    val serving = launch { listener.serve { datagrams.receiveEach { } } }
                    try {
                        withConnection("localhost", listener.port, dgramOptions, timeout = 10.seconds) { connection ->
                            val max = assertIs<NeverThis.TooLarge>(sendZeros(connection, OVERSIZED)).maxBytes
                            assertTrue(max.inWholeBytes in 1 until OVERSIZED, "the largest datagram is positive and below $OVERSIZED: $max")
                            assertEquals(
                                NeverThis.TooLarge(max + 1.bytes, max),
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

    /** Sends a datagram of [size] zero bytes and answers what the send came to. */
    private fun sendZeros(
        connection: QuicConnection,
        size: Int,
    ): DatagramSend {
        val out: PlatformBuffer = BufferFactory.deterministic().allocate(size.bytes)
        return try {
            repeat(size) { out.writeByte(0) }
            out.resetForRead()
            connection.datagrams.send(out)
        } finally {
            out.freeIfNeeded()
        }
    }

    private companion object {
        /** Far above any path's datagram room: a UDP payload never exceeds 64 KiB. */
        const val OVERSIZED = 65_536
    }
}
