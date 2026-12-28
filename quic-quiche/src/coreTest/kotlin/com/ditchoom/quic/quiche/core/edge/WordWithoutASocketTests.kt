package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.core.conn.NetworkChange
import com.ditchoom.quic.quiche.core.conn.NetworkWork
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The connection has no socket and every open is refused, so the rebind ladder has come to wait a minute, and later five. Then the system says
 * something of its network just as a socket can be had again. Real core on virtual time.
 */
class WordWithoutASocketTests {
    @Test
    fun aSocketIsAskedForAsTheSystemSpeaks() {
        val took =
            GONE.map { gone ->
                var took = 0L
                withoutASocket { run ->
                    run.pair.runFor(gone)
                    run.pair.refuseOpens = false
                    val from = run.pair.now()
                    run.says(NetworkChange.News)
                    run.pair.runUntil(within = 6.minutes) { run.pair.promotedAt > from }
                    took = (run.pair.promotedAt - from) / 1_000_000L
                }
                took
            }
        println("[no socket] a word as a socket can be had: mean ${took.average().toLong()} ms, most ${took.max()} ms: $took")
        assertTrue(took.max() <= RUNG + ROUND_TRIPS, "ms after each length without a socket: $took")
    }

    /** Refused opens cost no connection id, and are no closer together than the ladder's first wait. */
    @Test
    fun aSystemThatNeverStopsTalkingIsAnsweredWithNoMoreThanTheLaddersFirstWait() =
        withoutASocket { run ->
            run.pair.runFor(3.minutes)
            val ids = run.pair.clientSpareIds()
            val before = run.pair.openedAt.size
            repeat(6_000) {
                run.says(NetworkChange.News)
                run.pair.runFor(10.milliseconds)
            }
            val opens = run.pair.openedAt.drop(before)
            println("[no socket] 100 words a second, refused: ${opens.size} opens in a minute")
            assertTrue(opens.zipWithNext { a, b -> b - a }.all { it >= RUNG * 1_000_000L }, "$opens")
            assertEquals(ids, run.pair.clientSpareIds(), "ids went to opens that were refused")
        }

    /** A socket that opens and carries nothing costs an id: however much the system talks, no more go than without a word. */
    @Test
    fun aSystemThatNeverStopsTalkingSpendsNoIdsOnSocketsThatCarryNothing() {
        fun spares(speaks: (StandbyRun) -> Unit): List<Long> {
            val left = ArrayList<Long>()
            withoutASocket(refuses = false) { run ->
                repeat(60) {
                    repeat(100) {
                        speaks(run)
                        run.pair.runFor(10.milliseconds)
                    }
                    left += run.pair.clientSpareIds()
                }
            }
            return left
        }
        val quiet = spares {}
        val talked = spares { it.says(NetworkChange.News) }
        println("[no socket] spare ids each second: without a word $quiet, with a hundred a second $talked")
        assertTrue(talked.zip(quiet).all { (some, none) -> some >= none }, "$talked, without a word $quiet")
    }

    private fun withoutASocket(
        refuses: Boolean = true,
        body: suspend (StandbyRun) -> Unit,
    ) = standbyRun(options, attached = false) { run ->
        run.pair.runFor(5.seconds)
        run.pair.refuseOpens = refuses
        run.pair.defaultDark = !refuses
        run.pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
        body(run)
        assertIs<EdgeEnd.Open>(
            run.pair.client.connection
                .end(),
        )
    }

    private fun StandbyRun.says(change: NetworkChange) =
        pair.client.parts.conn
            .submit(NetworkWork(change))

    private val options =
        STANDBY_OPTIONS
            .withStandbyLink(StandbyLink.DefaultLinkOnly)
            .withIdleTimeout((IdleTimeout.After.of(2.hours) as IdleTimeout.After.Made.Ok).timeout)

    private companion object {
        val GONE: List<Duration> = listOf(1, 2, 5, 10, 20, 40, 70, 100, 130, 200, 300, 600, 1_200).map { it.seconds }

        /** The ladder's first wait, and the round trips a new path takes to carry, in milliseconds. */
        const val RUNG = 250L
        const val ROUND_TRIPS = 200L
    }
}
