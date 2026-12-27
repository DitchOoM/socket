package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicActivePathStats
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.read
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A server whose loop stalled in the handshake takes the stall as its first round-trip sample, so the drain of its peer's
 * close, three of its own probe timeouts, lasts as long as that sample makes it, and then it routes nothing. On a real core
 * client and server on one virtual clock: the stall is the client's second flight arriving 3 s after the server's first went
 * out, as when the server's process stalls between them; the drain's end is an exact time, not a wait that outlasts it.
 */
class CoreServerStalledHandshakeVirtualTests {
    private val options =
        QuicOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    @Test
    fun aServerWhoseHandshakeStalledDrainsItsPeersCloseForThreeOfItsOwnPtosAndThenRoutesNothing() =
        VirtualPair.with(options, start = PairStart.Started) { pair ->
            // The first flight is out; what the client answers it reaches the server 3 s late: its first round-trip sample.
            pair.runUntil { pair.sentBy(End.Server).isNotEmpty() }
            pair.link.oneWay(End.Server, STALL)
            pair.runUntil(within = 10.seconds) { pair.client.connection.state.value is ConnectionPhase.Established }
            pair.link.oneWay(End.Server, pair.oneWay)
            // The client's last flight is on its way: the server establishes when it lands.
            pair.runFor(STALL + pair.oneWay * 4)
            val serverCore = pair.accept()
            val server = serverCore.public()
            val client = pair.client.connection.public()
            val serving =
                launch {
                    server.handleStreams {
                        val stream = this as QuicStream
                        while (true) {
                            val text =
                                stream.receive.seam
                                    .read(
                                        Deadline.UntilClosed,
                                    ) { it.readText(it.remaining()) }
                                    .fold({ it }, { return@handleStreams })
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
                val path = assertIs<QuicActivePathStats.Measured>(assertIs<QuicStatsRead.Read>(read).stats.activePath)
                assertTrue(path.smoothedRtt >= STALL, "the stall is the server's first round-trip sample: ${path.smoothedRtt}")

                val closed = pair.now()
                pair.client.connection.closeNow(QuicError.NoError)
                pair.runFor(pair.oneWay * 2)
                assertEquals(1, pair.server.parts.connections, "the server still routes the peer's connection while it drains")
                pair.runUntil(within = 60.seconds) { pair.server.parts.connections == 0 }
                val drained = pair.now() - closed
                assertEquals(DRAIN_NANOS, drained, "the drain ended at an exact time after the close")
                val threePtos = (path.smoothedRtt + path.rttVariance * 4) * 3
                assertTrue(
                    drained.nanoseconds >= threePtos,
                    "three of the server's own PTOs (at least $threePtos of its 3 s sample) outlast any fixed wait: $drained ns",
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

        /** Three PTOs of a path whose first sample was the stall: well past fifteen seconds, found by running it. */
        const val DRAIN_NANOS = 17_842_265_616L
        const val PAYLOAD = "stalled-server-payload"
    }
}
