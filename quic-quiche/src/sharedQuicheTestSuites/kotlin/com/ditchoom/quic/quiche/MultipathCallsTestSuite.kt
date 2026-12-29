package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Every multipath call (RFC 10069) over a real quiche pair, on each backend's own binding. A binding that swaps two arguments, drops half
 * of a number or calls its neighbour compiles, so each test asks for what only the right call with the right arguments gives.
 */
abstract class MultipathCallsTestSuite {
    internal abstract fun simEnv(): MigrationSimEnv

    private fun multipath(
        client: Int = 3,
        server: Int = 3,
        block: MultipathByHand.() -> Unit,
    ) = recordedTest {
        val pair = MultipathByHand.open(simEnv(), client, server)
        try {
            pair.block()
        } finally {
            pair.close()
        }
    }

    /** A pair with path 1 open and proven from endpoint 1, and ids for paths up to 3. */
    private fun twoPaths(block: MultipathByHand.() -> Unit) =
        multipath {
            giveIds(1, 2, 3)
            assertEquals(PathOpening(1L), open(1))
            go()
            block()
        }

    @Test
    fun bothEndsOffersMakeTheLimit() =
        multipath(client = 5, server = 2) {
            for (conn in listOf(pair.client, pair.server)) assertEquals(PathIdLimit(2L), on(conn) { connMaxPathId(conn) })
        }

    @Test
    fun withoutAnOfferThereIsNoMultipath() =
        recordedTest {
            val env = simEnv()
            val pair = QuichePairByHand.open(env, configureClient = { env.api.configOfferMultipath(it, MultipathId(3)) })
            val plain = MultipathByHand(env.api, pair)
            try {
                plain.go()
                assertEquals(PathIdLimit.Without, plain.on(pair.client) { connMaxPathId(pair.client) })
                assertEquals(PathOpening(QUICHE_ERR_INVALID_STATE.toLong()), plain.open(1))
            } finally {
                plain.close()
            }
        }

    @Test
    fun anOfferOfMorePathsThanQuicheKeepsIsRefused() =
        recordedTest {
            val api = simEnv().api
            val config = api.configNew(1)
            assertEquals(0, api.configOfferMultipath(config, MultipathId(7)))
            assertEquals(QUICHE_ERR_INVALID_STATE, api.configOfferMultipath(config, MultipathId(8)))
            api.configFree(config)
        }

    @Test
    fun aRaisedLimitReachesThePeer() =
        multipath {
            for (conn in listOf(pair.client, pair.server)) assertEquals(0, on(conn) { connRaiseMaxPathId(conn, MultipathId(6)) })
            go()
            assertEquals(PathIdLimit(6L), on(pair.client) { connMaxPathId(pair.client) })
            assertEquals(ID_LIMIT, on(pair.client) { connRaiseMaxPathId(pair.client, MultipathId(8)) })
        }

    @Test
    fun idsAreCountedForTheirPath() =
        multipath {
            val (one, two) = listOf(Id(), Id())
            val room = on(pair.client) { connScidsLeftOnPath(pair.client, MultipathId(1)) }
            assertTrue(room >= 2, "room for $room ids")
            assertEquals(QuicheNumber(0L), one.give(pair.client, 1))
            assertEquals(QuicheNumber(0L), one.give(pair.client, 1), "the same id with the same token is the same id")
            assertEquals(QuicheNumber(INVALID_STATE), one.give(pair.client, 1, token = 1), "it has the token it was given with")
            assertEquals(QuicheNumber(INVALID_STATE), one.give(pair.client, 2), "it is another path's")
            assertEquals(room - 1, on(pair.client) { connScidsLeftOnPath(pair.client, MultipathId(1)) })
            assertEquals(room, on(pair.client) { connScidsLeftOnPath(pair.client, MultipathId(2)) })
            assertEquals(0L, on(pair.client) { connScidsLeftOnPath(pair.client, MultipathId(4)) }, "no such path is allowed")
            assertEquals(QuicheNumber(1L), two.give(pair.client, 1))
            listOf(one, two).forEach { it.free() }
        }

    @Test
    fun aPathIsOpenedBetweenItsAddresses() =
        multipath {
            assertEquals(PathOpening(QUICHE_ERR_OUT_OF_IDENTIFIERS.toLong()), open(1), "no end gave an id")
            go()
            giveIds(1, 2, 3)
            assertEquals(PathOpening(1L), open(1, initialRttNanos = 333.milliseconds.inWholeNanoseconds))
            val asked = paths(pair.client)[1]
            assertEquals(333.milliseconds.inWholeNanoseconds, asked.roundTripNanos, "not measured yet")
            assertEquals(false, asked.proven)
            assertEquals(PathOpening(INVALID_STATE), open(1), "another path has these addresses")
            assertEquals(PathOpening(2L), open(5))
            assertEquals(setOf(1, 5), pair.sends(pair.client).map { it.clientEndpoint }.toSet(), "each asks from its own address")
        }

    @Test
    fun openPathsAreToldAsTheyAre() =
        twoPaths {
            for (conn in listOf(pair.client, pair.server)) {
                val told = paths(conn)
                assertEquals(listOf(0, 1), told.map { it.id })
                assertEquals(listOf(true, true), told.map { it.proven })
                assertEquals(listOf(true, false), told.map { it.carries })
                assertEquals(listOf(false, false), told.map { it.silent })
                assertTrue(told.all { it.largest in 1200..QuichePairByHand.MAX_DATAGRAM }, "$told")
                assertEquals(2, openPaths(conn, room = 1), "both are counted, and one is written")
                assertEquals(2, openPaths(conn, room = 0))
            }
            val measured = paths(pair.client)[1].roundTripNanos
            assertEquals((MultipathByHand.ONE_WAY * 2).inWholeNanoseconds, measured)
        }

    @Test
    fun aPathThatAnswersNothingIsSilent() =
        twoPaths {
            assertTrue(pair.streamSend(pair.client, STREAM, "lost", fin = false) > 0)
            repeat(LOST_STEPS) {
                pair.exchange(MultipathByHand.ONE_WAY) { it.clientEndpoint == 1 }
                pair.elapse(100.milliseconds)
            }
            assertEquals(listOf(true, false), paths(pair.client).map { it.silent })
        }

    @Test
    fun theOrderedPathCarries() =
        twoPaths {
            assertEquals(QUICHE_ERR_INVALID_STATE, on(pair.client) { connCarryOnPath(pair.client, CarryOrder.on(MultipathId(2))) })
            assertEquals(0, on(pair.client) { connCarryOnPath(pair.client, CarryOrder.on(MultipathId(1))) })
            assertEquals(listOf(false, true), paths(pair.client).map { it.carries })
            assertEquals(setOf(1), leavesFrom(STREAM))
            assertEquals(0, on(pair.client) { connCarryOnPath(pair.client, CarryOrder.on(MultipathId.First)) })
            assertEquals(setOf(0), leavesFrom(STREAM))
        }

    @Test
    fun withoutAnOrderTheRuleChooses() =
        twoPaths {
            assertEquals(0, on(pair.client) { connCarryOnPath(pair.client, CarryOrder.on(MultipathId(1))) })
            assertEquals(0, on(pair.client) { connSetPathWish(pair.client, MultipathId(1), PathWish.Backup) })
            assertEquals(listOf(false, true), paths(pair.client).map { it.carries }, "an order is above a wish")
            assertEquals(0, on(pair.client) { connCarryOnPath(pair.client, CarryOrder.Rule) })
            assertEquals(listOf(true, false), paths(pair.client).map { it.carries })
        }

    @Test
    fun aMovedPathKeepsItsId() =
        twoPaths {
            assertEquals(QuicheNumber(1L), move(path = 1, endpoint = 7), "the second of the ids for path 1")
            val asks = pair.sends(pair.client).also { pair.deliver(it, pair.server) }.map { it.clientEndpoint }
            assertEquals(setOf(0, 7), asks.toSet(), "from its new address, and what is said of its old id on the other path")
            go()
            assertEquals(listOf(0, 1), paths(pair.client).map { it.id })
            assertEquals(QuicheNumber(INVALID_STATE), move(path = 3, endpoint = 8), "path 3 is not open")
        }

    @Test
    fun anAbandonedPathIsGoneAtBothEnds() =
        twoPaths {
            assertEquals(QUICHE_ERR_INVALID_STATE, on(pair.client) { connAbandonPath(pair.client, MultipathId(1), -1L) }, "no such code")
            assertEquals(0, on(pair.client) { connAbandonPath(pair.client, MultipathId(1), 0x3eL) })
            go()
            for (conn in listOf(pair.client, pair.server)) assertEquals(listOf(0), paths(conn).map { it.id })
            assertEquals(QUICHE_ERR_INVALID_STATE, on(pair.client) { connAbandonPath(pair.client, MultipathId.First, 0L) }, "the last one")
        }

    @Test
    fun aWishReachesThePeer() =
        twoPaths {
            for ((wish, backup) in listOf(PathWish.Backup to true, PathWish.Available to false)) {
                assertEquals(0, on(pair.client) { connSetPathWish(pair.client, MultipathId(1), wish) })
                go()
                for (conn in listOf(pair.client, pair.server)) assertEquals(listOf(false, backup), paths(conn).map { it.backup }, "$wish")
            }
        }

    @Test
    fun aStreamGoesWhereItIsPlaced() =
        twoPaths {
            fun place(place: StreamPlace) = on(pair.client) { connSetStreamPlace(pair.client, STREAM, place) }
            assertEquals(INVALID_STREAM_STATE, place(StreamPlace.Carrying), "there is no such stream yet")
            assertEquals(setOf(0), leavesFrom(STREAM))
            assertEquals(0, place(StreamPlace.only(MultipathId(1))))
            assertEquals(setOf(1), leavesFrom(STREAM))
            assertEquals(0, place(StreamPlace.Carrying))
            assertEquals(setOf(0), leavesFrom(STREAM))
            assertEquals(0, place(StreamPlace.prefer(MultipathId(1))))
            assertEquals(setOf(1), leavesFrom(STREAM))
            assertEquals(0, place(StreamPlace.Both))
            assertEquals(setOf(0, 1), leavesFrom(STREAM))
            // The two that name a path differ once it is gone.
            assertEquals(0, place(StreamPlace.prefer(MultipathId(3))))
            assertEquals(setOf(0), leavesFrom(STREAM))
            assertEquals(0, place(StreamPlace.only(MultipathId(3))))
            assertEquals(setOf(), leavesFrom(STREAM))
        }

    @Test
    fun anAnswerLeavesWhereItWasAskedOnceTheServerSaysSo() =
        twoPaths {
            leavesFrom(STREAM)
            assertEquals(0, on(pair.client) { connSetStreamPlace(pair.client, STREAM, StreamPlace.prefer(MultipathId(1))) })
            assertEquals(setOf(1), leavesFrom(STREAM), "the question")
            assertEquals(setOf(0), leavesFrom(STREAM, pair.server), "the answer goes with everything else")
            assertEquals(0, on(pair.server) { connAnswerWhereAsked(pair.server) })
            assertEquals(setOf(1), leavesFrom(STREAM), "the next question")
            assertEquals(setOf(1), leavesFrom(STREAM, pair.server), "the answer goes where it was asked")
        }

    @Test
    fun aHeldPathWritesNothingUntilItMayAgain() =
        twoPaths {
            assertEquals(0, on(pair.client) { connHoldPath(pair.client, MultipathId.First, PathWrites.Held) })
            assertEquals(setOf(), leavesFrom(STREAM))
            assertEquals(0, on(pair.client) { connHoldPath(pair.client, MultipathId(1), PathWrites.Held) })
            assertEquals(0, on(pair.client) { connHoldPath(pair.client, MultipathId.First, PathWrites.Go) })
            assertEquals(setOf(0), leavesFrom(STREAM))
            assertEquals(QUICHE_ERR_INVALID_STATE, on(pair.client) { connHoldPath(pair.client, MultipathId(2), PathWrites.Held) })
        }

    private companion object {
        val STREAM = QuicStreamId(0L)
        const val LOST_STEPS = 10
        const val ID_LIMIT = -17
        const val INVALID_STREAM_STATE = -7
        const val INVALID_STATE = QUICHE_ERR_INVALID_STATE.toLong()
    }
}
