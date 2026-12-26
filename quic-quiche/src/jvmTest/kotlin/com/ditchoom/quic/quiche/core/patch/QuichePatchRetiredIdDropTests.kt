package com.ditchoom.quic.quiche.core.patch

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.DEFAULT_PATH_LATENCY
import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuichePairByHand
import com.ditchoom.quic.quiche.jvmMigrationSimEnv
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A packet that bears a connection id the receiver no longer knows is discarded, not answered with a CONNECTION_CLOSE
 * (RFC 9000 §5.2): stock quiche maps the missed lookup to `InvalidState`, which closes the connection with
 * PROTOCOL_VIOLATION. Reachable in ordinary use: a client's packet sent before it moved and retired that id arrives
 * after the retirement, from a 4-tuple the server does not hold.
 *
 * Holds since quiche 0.30.2 (upstream 44016937, "path: release connection IDs after migration"), which replaced our patch 0020; what
 * stays of it is in `0023-retired-scid-still-received-on-a-held-path.patch`. The test stays.
 */
class QuichePatchRetiredIdDropTests {
    private val env = jvmMigrationSimEnv()

    @Test
    fun aPacketBearingARetiredIdFromAnAddressTheServerDoesNotHoldIsDroppedAndBothEndsStayOpen() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                val leftPath = 0
                val newPath = 1
                val stranger = 2
                val stream = QuicStreamId(0)

                fun on(endpoint: Int): (QuichePairByHand.Datagram) -> Boolean = { it.clientEndpoint == endpoint }
                pair.exchange(DEFAULT_PATH_LATENCY, on(leftPath))
                pair.issueSpareCids(pair.server)
                pair.issueSpareCids(pair.client)
                pair.exchange(DEFAULT_PATH_LATENCY, on(leftPath))

                // A write leaves on the left path, bearing the server's first id, and is held in flight.
                assertEquals(REQUEST.length, pair.streamSend(pair.client, stream, REQUEST, fin = false))
                val inFlight = pair.sends(pair.client)
                assertTrue(inFlight.isNotEmpty() && inFlight.all { it.clientEndpoint == leftPath }, "the write leaves on the left path")

                // The client moves, retires that id, and the server reads the retirement on the new path.
                assertIs<ProbeOutcome.Probed>(pair.probe(newPath))
                pair.exchange(DEFAULT_PATH_LATENCY, on(newPath))
                assertIs<MigrateOutcome.Migrated>(pair.migrate(newPath), "the client moves onto the validated path")
                assertEquals(0, pair.retireDcid(INITIAL_DCID_SEQ), "the client retires the left path's id")
                repeat(MOVE_ROUNDS) { pair.exchange(DEFAULT_PATH_LATENCY, on(newPath)) }
                assertEquals("open", pair.closed(pair.server), "the server is open before the late packet")

                // The held packet reaches the server from an address it never held.
                pair.deliver(inFlight.map { QuichePairByHand.Datagram(it.bytes, stranger) }, pair.server)
                assertEquals("open", pair.closed(pair.server), "a packet bearing a retired id must not close the server")

                pair.exchange(DEFAULT_PATH_LATENCY, on(newPath))
                assertEquals("open", pair.closed(pair.client), "the client's connection stays open")
                assertEquals(REQUEST to false, pair.readText(pair.server, stream), "the write is read once its retransmission arrives")
            } finally {
                pair.close()
            }
        }

    private companion object {
        const val REQUEST = "request"
        const val INITIAL_DCID_SEQ = 0L
        const val MOVE_ROUNDS = 4
    }
}
