package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun aServerChallengeLostOnTheNewPathIsAskedAgainWhileTrafficFlows() = askedAgainWithout(Lost.Challenge)

    /**
     * The client had the challenge and acknowledged it, and its PATH_RESPONSE, which is never sent again (RFC 9000 section
     * 13.3), was lost. No loss detection and no loss timer speaks for an acknowledged packet: the server asked no more, and stayed
     * under its sending limit for an unproven address (section 8.1) for as long as traffic flowed.
     */
    @Test
    fun aLostAnswerToTheServersChallengeIsAskedForAgainWhileTrafficFlows() = askedAgainWithout(Lost.Answer)

    private fun askedAgainWithout(lost: Lost) =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                pair.establishWithSpareIds()
                assertIs<ProbeOutcome.Probed>(pair.probe(MOVED_TO), "a spare id is held for the probe")
                // The client moves at once, as the walk's phone did: its data then reaches the server from the new
                // address and the server answers there, so every packet it sends keeps its loss timer pushed back.
                assertIs<MigrateOutcome.Migrated>(pair.migrate(MOVED_TO), "the probed path takes the connection")
                var droppedAt: Duration? = null
                var challenged = false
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
                    // The client answers in the first round it sends once it has the challenge; later rounds acknowledge it too.
                    val answers = lost == Lost.Answer && challenged && droppedAt == null && toServer.isNotEmpty()
                    if (answers) droppedAt = pair.elapsed else pair.deliver(toServer, pair.server)
                    pair.deliver(
                        toClient.filter { d ->
                            val challenge = !challenged && d.probesNewPath()
                            if (challenge) challenged = true
                            val drop = challenge && lost == Lost.Challenge
                            if (drop) droppedAt = pair.elapsed
                            !drop
                        },
                        pair.client,
                    )
                    if (droppedAt != null && pair.serverPathValidated()) validatedAt = pair.elapsed
                }
                val dropped =
                    assertNotNull(droppedAt, "the check of the new path had its ${lost.name} lost: ${pair.pathTable(pair.server)}")
                val took = validatedAt?.minus(dropped)
                assertNotNull(took, "the server never validated the new path in $RUN: ${pair.pathTable(pair.server)}")
                assertTrue(took <= BOUND, "the server validated the new path $took after its ${lost.name} was lost, over $BOUND")
            } finally {
                pair.close()
            }
        }

    /**
     * What a user sees of that lost answer: a download that begins as the client moves. The server may send three times what
     * it received on the unproven path until an answer arrives (RFC 9000 section 8.1), and never more.
     */
    @Test
    fun aDownloadIsHeldBackByALostAnswerForOneMoreQuestionOnly() =
        recordedTest {
            val undisturbed = download(Lost.Nothing)
            val disturbed = download(Lost.Answer)
            assertTrue(disturbed - undisturbed <= HELD_BACK, "a lost answer held the download back by ${disturbed - undisturbed}")
        }

    /** How long the client waits for [DOWNLOAD] bytes the server begins to send as it learns the client's new address. */
    private suspend fun download(lost: Lost): Duration {
        val pair = QuichePairByHand.open(env)
        try {
            pair.establishWithSpareIds()
            assertIs<ProbeOutcome.Probed>(pair.probe(MOVED_TO))
            assertIs<MigrateOutcome.Migrated>(pair.migrate(MOVED_TO))
            pair.streamSend(pair.client, QuicStreamId(0L), "x".repeat(MESSAGE), fin = true)
            val start = pair.elapsed
            var asked = Asked.NotYet
            var unwritten = DOWNLOAD
            var read = 0
            var heard = 0
            var said = 0
            while (read < DOWNLOAD) {
                assertTrue(pair.elapsed - start < RUN, "$read of $DOWNLOAD bytes in $RUN: ${pair.pathTable(pair.server)}")
                val toServer = pair.sends(pair.client)
                if (asked != Asked.NotYet && unwritten > 0) {
                    val wrote = pair.streamSend(pair.server, QuicStreamId(3L), "y".repeat(unwritten), fin = true)
                    if (wrote > 0) unwritten -= wrote
                }
                val toClient = pair.sends(pair.server)
                said += toClient.filter { it.clientEndpoint == MOVED_TO }.sumOf { it.bytes.size }
                if (pair.pathState(pair.server, MOVED_TO) == VALIDATING) {
                    assertTrue(said <= 3 * heard, "the server sent $said bytes to an unproven address for $heard received")
                }
                pair.elapse(ONE_WAY)
                val answers = asked == Asked.Waiting && toServer.isNotEmpty()
                if (answers) asked = Asked.Answered
                if (!(answers && lost == Lost.Answer)) {
                    heard += toServer.filter { it.clientEndpoint == MOVED_TO }.sumOf { it.bytes.size }
                    pair.deliver(toServer, pair.server)
                }
                if (asked == Asked.NotYet && toClient.any { it.probesNewPath() }) asked = Asked.Waiting
                pair.deliver(toClient, pair.client)
                read += pair.readAll(pair.client, QuicStreamId(3L)).first
            }
            return pair.elapsed - start
        } finally {
            pair.close()
        }
    }

    /** The mirror: the client checks a second path while the first carries, and the server's answer is what is lost. */
    @Test
    fun aLostAnswerToTheClientsProbeIsAskedForAgainWhileTrafficFlows() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                pair.establishWithSpareIds()
                assertIs<ProbeOutcome.Probed>(pair.probe(MOVED_TO))
                var asked = Asked.NotYet
                var lostAt = Duration.ZERO
                var sent = 0
                val end = pair.elapsed + RUN
                while (pair.elapsed < end && !pair.pathValidated(pair.client, MOVED_TO)) {
                    pair.streamSend(pair.client, QuicStreamId(4L * sent), "x".repeat(MESSAGE), fin = true)
                    pair.streamSend(pair.server, QuicStreamId(3L + 4L * sent), "y".repeat(MESSAGE), fin = true)
                    sent++
                    val toServer = pair.sends(pair.client)
                    val toClient = pair.sends(pair.server)
                    pair.elapse(ONE_WAY)
                    pair.deliver(toServer, pair.server)
                    if (asked == Asked.Waiting && toClient.isNotEmpty()) {
                        asked = Asked.Answered
                        lostAt = pair.elapsed
                    } else {
                        pair.deliver(toClient, pair.client)
                    }
                    if (asked == Asked.NotYet && toServer.any { it.probesNewPath() }) asked = Asked.Waiting
                }
                assertTrue(asked == Asked.Answered, "the server never answered: ${pair.pathTable(pair.client)}")
                assertTrue(pair.pathValidated(pair.client, MOVED_TO), "the probe never ended: ${pair.pathTable(pair.client)}")
                val took = pair.elapsed - lostAt
                assertTrue(took <= BOUND, "the client's probe ended $took after its answer was lost, over $BOUND")
            } finally {
                pair.close()
            }
        }

    /** A client whose every answer is lost and every acknowledgement arrives: the path ends as failed, as a silent one does. */
    @Test
    fun aPathWhoseAnswersNeverArriveIsGivenUp() =
        recordedTest {
            val pair = QuichePairByHand.open(env)
            try {
                pair.establishWithSpareIds()
                assertIs<ProbeOutcome.Probed>(pair.probe(MOVED_TO))
                assertIs<MigrateOutcome.Migrated>(pair.migrate(MOVED_TO))
                pair.elapse(ONE_WAY)
                pair.deliver(pair.sends(pair.client), pair.server)
                val start = pair.elapsed
                val failed = ArrayList<String>()
                var sent = 0
                while (pair.elapsed - start < RUN && failed.isEmpty()) {
                    // What the server sends now may ask, and the client answers in the round after it: that round is lost.
                    pair.deliver(pair.sends(pair.server), pair.client)
                    pair.sends(pair.client)
                    // The next rounds acknowledge it, and pay for the server's next question.
                    pair.streamSend(pair.client, QuicStreamId(4L * sent++), "x".repeat(LONG_MESSAGE), fin = true)
                    pair.deliver(pair.sends(pair.client), pair.server)
                    pair.ping(pair.server)
                    pair.deliver(pair.sends(pair.server), pair.client)
                    pair.deliver(pair.sends(pair.client), pair.server)
                    pair.elapse(ONE_WAY)
                    failed += pair.pathEvents(pair.server).filter { "FailedValidation" in it }
                }
                val took = pair.elapsed - start
                assertTrue(failed.isNotEmpty(), "never given up in $took: ${pair.pathTable(pair.server)}")
                assertTrue(took >= LEAST_WAIT, "given up after $took, before three probe timeouts of an unknown path")
                assertEquals(0L, pair.activePathIndex(pair.server), "the server is back on the path it knows")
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

    private fun QuichePairByHand.Datagram.probesNewPath(): Boolean = clientEndpoint == MOVED_TO && bytes.size >= CHALLENGE_DATAGRAM

    /** The server holds a validated path besides the one the connection began on. */
    private fun QuichePairByHand.serverPathValidated(): Boolean = pathValidated(server, MOVED_TO)

    private fun QuichePairByHand.pathValidated(
        conn: QuicheConn,
        idx: Int,
    ): Boolean = pathState(conn, idx) == VALIDATED

    private fun QuichePairByHand.pathState(
        conn: QuicheConn,
        idx: Int,
    ): Long? = if (pathCount(conn) > idx) env.api.connPathStats(conn, idx.toLong())?.validationState else null

    /** Which datagram of the server's check of the new path never arrives. */
    private enum class Lost { Nothing, Challenge, Answer }

    /** How far the first question about the new path came. */
    private enum class Asked { NotYet, Waiting, Answered }

    private companion object {
        const val MOVED_TO = 1
        const val VALIDATING = 1L // no answer yet: the sending limit holds
        const val VALIDATED = 3L
        const val CHALLENGE_DATAGRAM = 1200 // a probe is padded to a full datagram
        const val MESSAGE = 40

        const val LONG_MESSAGE = 250
        const val DOWNLOAD = 200_000
        val ONE_WAY = 30.milliseconds
        val STEP = 5.milliseconds
        val MESSAGE_EVERY = 50.milliseconds

        /** One PTO of the 60 ms path is about 200 ms; the client's own challenge repeats after about a second. */
        val BOUND = 3.seconds
        val RUN = 40.seconds

        /** One question more: its wait of one PTO and its round trip, and what the smaller start costs the download. */
        val HELD_BACK = 1.seconds

        /** Three probe timeouts of kInitialRtt and a 25 ms acknowledgement delay (RFC 9000 section 8.2.4, RFC 9002 section 6.2). */
        val LEAST_WAIT = 3_072.milliseconds
    }
}
