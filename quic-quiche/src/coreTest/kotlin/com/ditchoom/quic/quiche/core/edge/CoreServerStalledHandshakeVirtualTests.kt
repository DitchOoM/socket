package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicRoundTrip
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A server whose loop stalled in the handshake has the stall as its first round-trip sample. The first sample after the handshake shows that it was
 * a late acknowledgement and no round trip, so the drain of its peer's close is three probe timeouts of the path as it is, and then the server
 * routes nothing. On a real core
 * client and server on one virtual clock: the client has answered the server's first flight
 * when both stand still for 3 s, as when the server's process stalls; the drain's end is an exact time, not a wait that outlasts it.
 */
class CoreServerStalledHandshakeVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    @Test
    fun aServerWhoseHandshakeStalledDrainsItsPeersCloseForThreePtosOfThePathAndThenRoutesNothing() =
        VirtualPair.with(options, start = PairStart.Started) { pair ->
            // The client has answered the server's first flight when the server stalls: it reads the answer 3 s late.
            val way = pair.oneWay
            pair.runUntil { pair.sentBy(End.Server).isNotEmpty() }
            pair.runFor(way)
            pair.stall(STALL)
            pair.runUntil(within = 10.seconds) { pair.client.connection.state.value is ConnectionPhase.Established }
            pair.runFor(way * 4)
            val serverCore = pair.accept()
            val server = serverCore.public()
            val client = pair.client.connection.public()
            val serving =
                launch {
                    server.acceptEachStream {
                        val stream = this as QuicStream
                        while (true) {
                            val text =
                                stream.receive.seam
                                    .read(
                                        Deadline.UntilClosed,
                                    ) { it.readText(it.remaining()) }
                                    .fold({ it }, { return@acceptEachStream })
                            stream.send.seam.writeAndFree(text(text), SendEnd.More)
                        }
                    }
                }
            try {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                var echoed: String? = null
                launch {
                    stream.send.seam.writeAndFree(text(PAYLOAD), SendEnd.More)
                    echoed =
                        stream.receive.seam
                            .read(Deadline.Within(5.seconds)) { it.readText(it.remaining()) }
                            .fold({ it }, { "no: $it" })
                }
                pair.runUntil { echoed != null }
                assertEquals(PAYLOAD, echoed, "the stalled server echoes")
                var read: QuicStatsRead = QuicStatsRead.Ended
                launch { read = serverCore.stats() }
                pair.runUntil { read is QuicStatsRead.Read }
                val path =
                    assertIs<QuicRoundTrip.Measured>(
                        assertIs<QuicStatsRead.Read>(read)
                            .stats.paths
                            .single()
                            .roundTrip,
                    )
                assertTrue(path.longest >= STALL, "the stall is a round-trip sample of the server's: $path")

                val closed = pair.now()
                pair.client.connection.closeNow(QuicError.NoError)
                pair.runFor(way * 2)
                assertEquals(1, pair.server.parts.connections, "the server still routes the peer's connection while it drains")
                pair.runUntil(within = 60.seconds) { pair.server.parts.connections == 0 }
                val drained = pair.now() - closed
                assertEquals(DRAIN_NANOS, drained, "the drain ended at an exact time after the close")
                // RFC 9000 section 10.2: at least three PTOs. Smoothed and four variances of the link's own round trip are no more than three of it.
                val roundTrip = way * 2
                assertTrue(
                    drained.nanoseconds in roundTrip * 3..roundTrip * 12,
                    "the drain lasts as long as the stall made it: $drained ns",
                )
                assertEquals(0, pair.server.parts.connections)
            } finally {
                serving.cancel()
            }
        }

    private fun text(payload: String) =
        BufferPool.io.allocate(payload.length.bytes).apply {
            writeText(payload)
            resetForRead()
        }

    private companion object {
        val STALL = 3.seconds

        /** Three PTOs of a path of 60 ms, whatever its first sample was, found by running it. */
        const val DRAIN_NANOS = 480_000_000L
        const val PAYLOAD = "stalled-server-payload"
    }
}
