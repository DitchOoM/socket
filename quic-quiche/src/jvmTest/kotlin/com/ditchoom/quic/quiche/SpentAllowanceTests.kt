package com.ditchoom.quic.quiche

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A server that sent three times what it received from an address nothing has proved (RFC 9000 section 8.1) can ask that address
 * nothing more until the client's next datagram. That is no sign that the client is gone: the connection waits, for the
 * client or for its idle timeout. A real quiche pair on virtual time, 30 ms each way.
 */
class SpentAllowanceTests {
    private val env = jvmMigrationSimEnv()

    /** The client moved and its old path is gone; all the server's allowance buys is lost, and the client is quiet for a while. */
    @Test
    fun aClientThatSpeaksAgainFindsItsConnection() =
        recordedTest {
            for (quiet in QUIET) {
                val run = moved(OldPath.Gone)
                run.serverAlone(quiet)
                assertEquals(QuichePairByHand.Ending.Open, run.pair.ending(run.pair.server), "after $quiet: ${run.table()}")
                val start = run.pair.elapsed
                run.exchangeUntilRead()
                val took = run.pair.elapsed - start
                run.pair.close()
                assertTrue(took <= RESUMED, "the client had its download $took after it spoke, $quiet quiet before")
            }
        }

    /** The same, and the client never speaks again. */
    @Test
    fun aClientThatWentAwayIsEndedByTheIdleTimeout() =
        recordedTest {
            val run = moved(OldPath.Gone)
            val start = run.pair.elapsed
            val fired = run.serverAlone(IDLE - ONE_WAY)
            assertEquals(QuichePairByHand.Ending.Open, run.pair.ending(run.pair.server), "before the idle timeout: ${run.table()}")
            run.serverAlone(ONE_WAY * 2)
            val ending = run.pair.ending(run.pair.server)
            run.pair.close()
            assertEquals(QuichePairByHand.Ending.IdleTimeout, ending, "after ${run.pair.elapsed - start}")
            assertTrue(fired <= MOST_TIMERS, "$fired timers fired in $IDLE")
        }

    /**
     * The old path is there: the server goes back to it as soon as an answer is missed, for the address may be somebody else's. The
     * new path is not given up for that before an unknown path has had its time to answer.
     */
    @Test
    fun aServerWithAPathToGoBackToTakesItAndTheNewOneKeepsItsTime() =
        recordedTest {
            val run = moved(OldPath.Usable)
            val pair = run.pair
            val start = pair.elapsed
            while (pair.activePathIndex(pair.server) != 0L && pair.elapsed - start < IDLE) run.serverAlone(STEP)
            val back = pair.elapsed - start
            while (pair.pathEvents(pair.server).none { "FailedValidation" in it } && pair.elapsed - start < IDLE) run.serverAlone(STEP)
            val failed = pair.elapsed - start
            run.exchangeUntilRead()
            pair.close()
            assertTrue(back <= ONE_PTO, "back on the old path after $back")
            assertTrue(failed in LEAST_WAIT..MOST_WAIT, "the new path given up after $failed")
        }

    /**
     * Somebody copies the client's datagram and sends it on from an address of its own, sooner than the client's arrives: that
     * address gets no more than three times its bytes, and the client's next datagram takes the connection back.
     */
    @Test
    fun aCopyFromAnotherAddressCostsThreeTimesItsBytes() =
        recordedTest {
            val run = Run(QuichePairByHand.open(env, options = OPTIONS), env.api, own = setOf(0))
            run.establish()
            val pair = run.pair
            pair.streamSend(pair.client, REQUEST, "x".repeat(MESSAGE), fin = true)
            val copied = pair.sends(pair.client).map { QuichePairByHand.Datagram(it.bytes, MOVED_TO) }
            run.toServer(copied)
            run.unwritten = DOWNLOAD
            run.serverAlone(ONE_WAY)
            assertEquals(1L, pair.activePathIndex(pair.server), "the copy took the connection: ${run.table()}")
            assertTrue(run.said > 0, "nothing was sent to the copy's address")
            // The client heard no answer: its probe timeout sends the request again.
            val start = pair.elapsed
            run.exchangeUntilRead()
            val took = pair.elapsed - start
            pair.close()
            assertTrue(took <= RESUMED, "the client had its download after $took")
        }

    /** Whether the server can go back to the path the client left. */
    private enum class OldPath { Usable, Gone }

    /** The client moved and the server learned of it by one short request, with [DOWNLOAD] bytes to send for it. */
    private suspend fun moved(old: OldPath): Run {
        val run = Run(QuichePairByHand.open(env, options = OPTIONS), env.api)
        run.establish()
        val pair = run.pair
        assertIs<ProbeOutcome.Probed>(pair.probe(MOVED_TO))
        assertIs<MigrateOutcome.Migrated>(pair.migrate(MOVED_TO))
        // The client's question, a full datagram, is lost: only the short request pays for what the server sends.
        pair.sends(pair.client)
        pair.streamSend(pair.client, REQUEST, "x".repeat(MESSAGE), fin = true)
        run.toServer(pair.sends(pair.client))
        assertEquals(1L, pair.activePathIndex(pair.server), run.table())
        // Without an id of the client's the old path is no way back.
        if (old == OldPath.Gone) assertEquals(0, pair.retireDcid(0L, pair.server))
        run.unwritten = DOWNLOAD
        return run
    }

    private class Run(
        val pair: QuichePairByHand,
        private val api: QuicheApi,
        /** The client's own endpoints: what the server sends to another reaches somebody else. */
        private val own: Set<Int> = setOf(0, MOVED_TO),
    ) {
        /** Bytes the server sent to the new address before it was proved, and received from there. */
        var said = 0
            private set
        private var heard = 0
        var unwritten = 0
        private var read = 0

        fun table() = "${pair.closed(pair.server)} ${pair.pathTable(pair.server)}"

        fun establish() {
            pair.handshakeUpToTheClientsFinished(ONE_WAY)
            pair.exchange(ONE_WAY) { true }
            pair.issueSpareCids(pair.server)
            pair.issueSpareCids(pair.client)
            pair.exchange(ONE_WAY) { true }
        }

        fun toServer(datagrams: List<QuichePairByHand.Datagram>) {
            heard += datagrams.filter { it.clientEndpoint == MOVED_TO }.sumOf { it.bytes.size }
            pair.deliver(datagrams, pair.server)
        }

        private fun fromServer(): List<QuichePairByHand.Datagram> {
            if (unwritten > 0) {
                val wrote = pair.streamSend(pair.server, DOWN, "y".repeat(unwritten), fin = true)
                if (wrote > 0) unwritten -= wrote
            }
            val out = pair.sends(pair.server)
            if (!proved()) {
                said += out.filter { it.clientEndpoint == MOVED_TO }.sumOf { it.bytes.size }
                assertTrue(said <= 3 * heard, "$said bytes to an unproved address for $heard received")
            }
            return out
        }

        private fun proved(): Boolean =
            pair.pathCount(pair.server) > MOVED_TO &&
                pair.onClock(pair.server) { api.connPathStats(pair.server, MOVED_TO.toLong()) }?.validationState == VALIDATED

        /** [span] in which the client says nothing and hears nothing; how many of the server's timers fired. */
        fun serverAlone(span: Duration): Int {
            var fired = 0
            val until = pair.elapsed + span
            fromServer()
            while (pair.elapsed < until) {
                pair.elapse(STEP, firing = listOf(pair.server)) { check(++fired < SPINNING) { "the server's timer spins: ${table()}" } }
                fromServer()
            }
            return fired
        }

        /** Both ends speak, nothing is lost, until the client read all. */
        fun exchangeUntilRead() {
            val start = pair.elapsed
            pair.ping(pair.client)
            while (read < DOWNLOAD) {
                assertTrue(pair.elapsed - start < IDLE, "$read of $DOWNLOAD bytes: ${table()}")
                val up = pair.sends(pair.client)
                val down = fromServer()
                pair.elapse(ONE_WAY)
                toServer(up)
                pair.deliver(down.filter { it.clientEndpoint in own }, pair.client)
                read += pair.readAll(pair.client, DOWN).first
            }
        }
    }

    private companion object {
        const val MOVED_TO = 1
        const val VALIDATED = 3L
        const val MESSAGE = 40
        const val DOWNLOAD = 50_000
        val REQUEST = QuicStreamId(0L)
        val DOWN = QuicStreamId(3L)
        val ONE_WAY = 30.milliseconds
        val STEP = 10.milliseconds
        val QUIET = listOf(500.milliseconds, 2.seconds, 5.seconds, 20.seconds)
        val IDLE = 30.seconds
        val OPTIONS = migrationSimOptions(idleTimeout = (IdleTimeout.After.of(IDLE) as IdleTimeout.After.Made.Ok).timeout)

        /** From the client's first word: a question, its answer, and the download at the size it starts with. */
        val RESUMED = 2.seconds

        /** The first probe timeout of a path without a sample, and a step. */
        val ONE_PTO = 1_034.milliseconds

        /** Three probe timeouts of a path without a sample, 1,024 ms each (RFC 9000 section 8.2.4). */
        val LEAST_WAIT = 3_072.milliseconds
        val MOST_WAIT = 3_200.milliseconds

        /** Probe timeouts double: in 30 s five of the new path, from 1,024 ms, and nine of the old one, from 72 ms. */
        const val MOST_TIMERS = 14
        const val SPINNING = 1_000
    }
}
