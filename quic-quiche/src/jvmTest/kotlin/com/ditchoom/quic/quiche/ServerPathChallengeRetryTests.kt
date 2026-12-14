package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A real quiche pair on a 60 ms round trip, on virtual time. The client moves to a new address and the downlink loses
 * the one datagram carrying the server's PATH_CHALLENGE (iPhone walk 2, 2026-12-13: the server's challenge was lost
 * and it sent no other for 19 s while the connection carried traffic and its loss timer never fired). The server
 * must ask again once loss detection passes the challenge, as it does once a loss timer passes one, and must not
 * wait for a timer a flowing connection keeps pushing back (RFC 9000 §8.2.4: a challenge is sent more than once;
 * the validation timeout is at least three PTOs).
 */
class ServerPathChallengeRetryTests {
    private val env = jvmMigrationSimEnv()

    @Test
    fun aServerChallengeLostOnTheNewPathIsAskedAgainWhileTrafficFlows() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                pair.establishWithSpareIds()
                assertIs<ProbeOutcome.Probed>(pair.probe(MOVED_TO), "a spare id is held for the probe")
                // The client moves at once, as the walk's phone did: its data then reaches the server from the new
                // address and the server answers there, so every packet it sends keeps its loss timer pushed back.
                assertIs<MigrateOutcome.Migrated>(pair.migrate(MOVED_TO), "the probed path takes the connection")
                var droppedAt: Duration? = null
                var validatedAt: Duration? = null
                var sent = 0
                var nextMessage = Duration.ZERO
                val end = pair.elapsed + RUN
                while (pair.elapsed < end && validatedAt == null) {
                    if (pair.elapsed >= nextMessage) {
                        nextMessage = pair.elapsed + MESSAGE_EVERY
                        pair.streamSend(pair.client, QuicStreamId(4L * sent), "x".repeat(MESSAGE), fin = true)
                        pair.streamSend(pair.server, QuicStreamId(3L + 4L * sent), "y".repeat(MESSAGE), fin = true)
                        sent++
                    }
                    val toServer = pair.sends(pair.client)
                    val toClient = pair.sends(pair.server)
                    pair.elapse(STEP)
                    pair.deliver(toServer, pair.server)
                    pair.deliver(
                        toClient.filter { d ->
                            val challenge = droppedAt == null && d.clientEndpoint == MOVED_TO && d.bytes.size >= CHALLENGE_DATAGRAM
                            if (challenge) droppedAt = pair.elapsed
                            !challenge
                        },
                        pair.client,
                    )
                    if (droppedAt != null && pair.serverPathValidated()) validatedAt = pair.elapsed
                }
                val dropped = assertNotNull(droppedAt, "the server challenged the new path: ${pair.pathTable(pair.server)}")
                val took = validatedAt?.minus(dropped)
                assertNotNull(took, "the server never validated the new path in $RUN: ${pair.pathTable(pair.server)}")
                assertTrue(took <= BOUND, "the server validated the new path $took after its challenge was lost, over $BOUND")
            } finally {
                pair.close()
            }
        }

    private fun QuichePairByHand.establishWithSpareIds() {
        handshakeUpToTheClientsFinished(ONE_WAY)
        exchange(ONE_WAY) { true }
        issueSpareCids(server)
        issueSpareCids(client)
        exchange(ONE_WAY) { true }
        assertTrue(confirmed(client), "the client's handshake is confirmed")
    }

    /** The server holds a validated path besides the one the connection began on. */
    private fun QuichePairByHand.serverPathValidated(): Boolean = pathValidated(server, MOVED_TO)

    private fun QuichePairByHand.pathValidated(
        conn: QuicheConn,
        idx: Int,
    ): Boolean = pathCount(conn) > idx && env.api.connPathStats(conn, idx.toLong())?.validationState == VALIDATED

    private companion object {
        const val MOVED_TO = 1
        const val VALIDATED = 3L
        const val CHALLENGE_DATAGRAM = 1200 // a probe is padded to a full datagram
        const val MESSAGE = 40
        val ONE_WAY = 30.milliseconds
        val STEP = 5.milliseconds
        val MESSAGE_EVERY = 50.milliseconds

        /** One PTO of the 60 ms path is about 200 ms; the client's own challenge repeats after about a second. */
        val BOUND = 3.seconds
        val RUN = 40.seconds
    }
}
