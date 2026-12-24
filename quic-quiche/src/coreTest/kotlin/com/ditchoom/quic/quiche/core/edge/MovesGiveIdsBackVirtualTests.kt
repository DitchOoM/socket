package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.StandbyLink
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.testkit.search.SearchBreadth
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * However a connection moved, landed or not, on a link that delays, reorders and loses: once all is quiet each end holds as many
 * spare ids of its peer's as at the start. An id that stays with a path nobody uses is gone for good, and an end without one
 * cannot leave a dead path.
 */
class MovesGiveIdsBackVirtualTests {
    @Test
    fun onceAllIsQuietBothEndsHoldTheIdsTheyStartedWith() {
        var moves = 0
        val short = ArrayList<String>()
        for (seed in SEEDS.seeds) {
            val server = SpareIds()
            val standby = ScriptedStandby()
            VirtualPair.with(OPTIONS, standby = standby.source, serverApi = server::over, linkSeed = seed) { pair ->
                val run = StandbyRun(pair, standby)
                run.start(this)
                val echo = run.echoing(this)
                try {
                    pair.runFor(3.seconds)
                    val before = pair.clientSpareIds() to server.now()
                    val random = Random(seed)
                    pair.link.both {
                        delay(Duration.ZERO, 40.milliseconds)
                        drop(LOSS)
                    }
                    repeat(EPISODES) { episode(run, random) }
                    pair.link.both { }
                    pair.defaultDark = false
                    pair.pinnedDark = false
                    pair.runFor(QUIET)
                    assertIs<EdgeEnd.Open>(pair.client.connection.end(), "seed $seed")
                    val after = pair.clientSpareIds() to server.now()
                    if (after != before) short += "seed $seed: client and server held $before spare ids, now $after"
                    moves += pair.pins.size
                } finally {
                    echo.cancel()
                    run.stop()
                }
            }
        }
        assertEquals(emptyList(), short)
        assertTrue(moves > SEEDS.count * EPISODES / 2, "only $moves moves were asked for")
    }

    /** One stop of a route, with the other radio there after a while or not at all, or a move the platform asks for. */
    private suspend fun episode(
        run: StandbyRun,
        random: Random,
    ) {
        val pair = run.pair
        if (random.nextInt(3) == 0) {
            pair.client.parts.migrate(ANY_V4, RttPrior.CONFIGURED, pair.freshNetwork(), need = Need.entries.random(random))
        } else {
            pair.defaultDark = true
        }
        pair.pinnedDark = random.nextInt(4) == 0
        pair.runFor(random.nextInt(700, 1_300).milliseconds)
        if (random.nextInt(4) != 0) run.standby.attach()
        pair.runFor(random.nextInt(0, 1_500).milliseconds)
        pair.defaultDark = false
        pair.runFor(random.nextInt(0, 4_000).milliseconds)
        run.standby.detach()
        pair.runFor(random.nextInt(0, 90_000).milliseconds)
    }

    /** The server's quiche, asked how many of the client's ids it has to spare. */
    private class SpareIds {
        private var count: () -> Long = { 0L }

        fun now(): Long = count()

        fun over(inner: QuicheApi): QuicheApi =
            object : QuicheApi by inner {
                override fun connRecv(
                    conn: QuicheConn,
                    buf: Long,
                    bufLen: Int,
                    recvInfo: QuicheRecvInfo,
                ): Int {
                    count = { inner.connAvailableDcids(conn) }
                    return inner.connRecv(conn, buf, bufLen, recvInfo)
                }
            }
    }

    private companion object {
        /** The loss, delay and move draws of 24 seeds on the desktop; an emulator runs the first 4 of them (a seeded search of common code). */
        val SEEDS = SearchBreadth.of(onDesktop = 24, onEmulator = 4)
        const val EPISODES = 12
        const val LOSS = 0.05

        /** Longer than any wait of a return, a claim or a probe given up. */
        val QUIET = 400.seconds
        val OPTIONS =
            STANDBY_OPTIONS
                .withStandbyLink(StandbyLink.OnDemand)
                .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
    }
}
