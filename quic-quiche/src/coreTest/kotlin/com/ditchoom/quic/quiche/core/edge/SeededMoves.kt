package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.time.RttPrior
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A connection that moves [episodes] times, landed or not, on a link that delays, reorders and loses [loss] of the datagrams each way,
 * then is left alone: every draw but quiche's own is the seed's, and those too where the ends' apis are seeded ones.
 */
internal class SeededMoves(
    private val loss: Double,
    private val episodes: Int = EPISODES,
    private val clientApi: (QuicheApi) -> QuicheApi = { it },
    private val serverApi: (QuicheApi) -> QuicheApi = { it },
) {
    /** How a run ended. */
    sealed interface Outcome {
        /** Both ends hold the ids they started with, after [moves] moves. */
        data class Whole(
            val moves: Int,
        ) : Outcome

        /** An end holds fewer or more of its peer's spare ids than at the start: client and server, [before] and [after]. */
        data class IdsMissing(
            val before: Pair<Long, Long>,
            val after: Pair<Long, Long>,
        ) : Outcome

        /** The connection did not live to the end. */
        data class Ended(
            val how: ConnEnd,
        ) : Outcome
    }

    fun run(seed: Long): Outcome {
        val server = SpareIds()
        val standby = ScriptedStandby()
        var outcome: Outcome = Outcome.Whole(0)
        VirtualPair.with(
            OPTIONS,
            standby = standby.source,
            clientApi = clientApi,
            serverApi = { server.over(serverApi(it)) },
            linkSeed = seed,
        ) { pair ->
            val run = StandbyRun(pair, standby)
            run.start(this)
            val echo = run.echoing(this)
            try {
                pair.runFor(3.seconds)
                val before = pair.clientSpareIds() to server.now()
                val random = Random(seed)
                pair.link.both {
                    delay(Duration.ZERO, 40.milliseconds)
                    drop(loss)
                }
                repeat(episodes) { if (pair.client.connection.end() is EdgeEnd.Open) episode(run, random) }
                pair.link.both { }
                pair.defaultDark = false
                pair.pinnedDark = false
                pair.runFor(QUIET)
                outcome =
                    when (val end = pair.client.connection.end()) {
                        is EdgeEnd.Open -> {
                            val after = pair.clientSpareIds() to server.now()
                            if (after == before) Outcome.Whole(pair.pins.size) else Outcome.IdsMissing(before, after)
                        }
                        is EdgeEnd.Ended -> Outcome.Ended(end.end)
                    }
            } finally {
                echo.cancel()
                run.stop()
            }
        }
        return outcome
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

    companion object {
        const val EPISODES = 12

        /** Longer than any wait of a return, a claim or a probe given up. */
        private val QUIET = 400.seconds
        private val OPTIONS =
            STANDBY_OPTIONS
                .withStandbyLink(StandbyLink.OnDemand)
                .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
    }
}
