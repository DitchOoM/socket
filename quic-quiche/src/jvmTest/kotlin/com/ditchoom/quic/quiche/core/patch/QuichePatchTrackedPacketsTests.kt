@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.patch

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicPeerViolated
import com.ditchoom.quic.quiche.core.edge.EdgeEnd
import com.ditchoom.quic.quiche.core.edge.End
import com.ditchoom.quic.quiche.core.edge.KeyLogging
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.inject.PacketInjector
import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener
import com.ditchoom.quic.quiche.core.inject.QuicPacketOpener.Located
import com.ditchoom.quic.quiche.core.testing.filesByName
import com.ditchoom.quic.quiche.core.testing.scratchDirectory
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Regression guard for `0113-limit-of-tracked-packets.patch` through the core: a peer that keeps sending and never acknowledges gets an
 * acknowledgement for each of its packets, however many there are, and the connection does not end by it. What the server keeps of them is
 * bounded by the patch's own tests (`records_of_sent_packets_are_bounded`). Red against a quiche that closes at a number of sent packets.
 */
class QuichePatchTrackedPacketsTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun aPeerThatNeverAcknowledgesDoesNotEndTheConnection() {
        val dir = scratchDirectory("quic-tracked-packets")
        val keyLog = "client.keys"
        val seen = ArrayList<Observed>()
        VirtualPair.with(options, clientApi = { KeyLogging(it, "$dir/$keyLog") }) { pair ->
            val served = pair.accept()
            val on = assertIs<Watch.On>(Watch.of(Observer { seen += it }, DrainStart { it.drain() }))
            served.edge.watch.observe(on, Where.Link("quic#server"), BufferPool.io, TestTimeSource())
            pair.runFor(1.seconds)
            val injector =
                PacketInjector(
                    listOf(pair.sent.first { it.from == End.Client }.bytes),
                    QUIC_ISSUED_CONN_ID_LEN,
                ) { filesByName(dir)[keyLog].orEmpty() }
            // From here the client is the test: what its own quiche writes, and what the server answers it, is lost.
            pair.carries = 0
            val last = pair.sent.last { it.from == End.Client && (it.bytes[0].toInt() and 0x80) == 0 }.bytes
            val (keys, opened) = injector.openOneRtt(last)
            val header = QuicPacketOpener.locate(last, QUIC_ISSUED_CONN_ID_LEN).single() as Located.Short
            val dcid = last.copyOfRange(header.start + 1, header.pnOffset)
            val before = pair.sent.size
            var number = opened.packetNumber
            repeat(PACKETS) {
                // Every number is one gap after the last, which the server acknowledges at once.
                number += 3
                val ping = QuicPacketOpener.sealOneRtt(dcid, number, PING, keys)
                pair.link.mtu = ping.size
                check(pair.link.admit(End.Client, ping.size))
                pair.link.carry(End.Client, ping, pair.clientPort(), pair.clientAddress())
                pair.carries = 0
                pair.runFor(STEP)
            }
            val answers = pair.sent.drop(before).filter { it.from == End.Server }
            assertIs<EdgeEnd.Open>(served.end(), "ended after ${answers.size} answers")
            assertTrue(answers.size > UPSTREAMS_LIMIT, "${answers.size} answers")
            assertEquals(emptyList(), injector.closesIn(answers.takeLast(1).map { it.bytes }))
        }
        assertEquals(emptyList(), seen.filterIsInstance<QuicPeerViolated>())
    }

    private companion object {
        /** Sent packets without an acknowledgement at which quiche 0.30.2 closes. */
        const val UPSTREAMS_LIMIT = 22_000

        /** One in a hundred shares its acknowledgement with the next. */
        const val PACKETS = UPSTREAMS_LIMIT + 2_000
        val PING = byteArrayOf(0x01) + ByteArray(16)

        /** Longer than the link's delay is not needed: the datagrams follow each other on it. */
        val STEP = 100.microseconds
    }
}
