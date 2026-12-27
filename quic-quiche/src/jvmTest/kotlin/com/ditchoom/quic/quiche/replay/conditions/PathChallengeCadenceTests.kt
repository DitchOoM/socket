package com.ditchoom.quic.quiche.replay.conditions

import com.ditchoom.quic.quiche.core.life.ConnEnd
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A client whose socket moved validates the new path over an 80 ms one-way link that loses the first answers the server
 * sends there, on virtual time. It asks again at the pace a new connection sends Initials (RFC 9000 §8.2.1), two for each wait,
 * which is twice the one before, quiche's loss timer and the connection's own questions counted together, from one validation of the
 * path to the next. So the first lost answers cost little, and each one after them more. An answer that is lost and a question of the
 * server's that arrives show that the path carries, and it is asked at the first pace again: hence no longer for four lost than for three.
 */
class PathChallengeCadenceTests {
    @Test
    fun eachLostPathResponseCostsNoMoreThanTheNextWaitOfAnInitial() {
        for ((lost, bound) in MIGRATED_BY) {
            val replayed = ConditionReplay(move(flowingAfterMove()), 1L, lost).run()
            val took = replayed.moveToMigrated() ?: throw AssertionError("$lost answers lost: never migrated, ${replayed.pathMarks}")
            assertTrue(took <= bound, "$lost answers lost: migrated $took after the move, over $bound: ${replayed.pathMarks}")
        }
    }

    /**
     * A new path that carries nothing is challenged at a bounded rate: the first validation is abandoned within three
     * of the larger of the two paths' PTOs, later ones are spaced out, and the idle timeout ends the connection.
     */
    @Test
    fun aNewPathThatNeverAnswersIsChallengedAtABoundedRateUntilTheIdleTimeout() {
        val dead =
            listOf(
                LinkWindow.Flowing(Duration.ZERO, MOVE_AT - FADE, ONE_WAY, NONE, NONE),
                LinkWindow.Outage(MOVE_AT - FADE, RUN_FOR),
            )
        val replayed = ConditionReplay(move(dead), 1L).run()
        val ended = replayed.outcome as? Outcome.Ended ?: throw AssertionError("did not end: ${replayed.describe()}")
        assertTrue(ended.end == ConnEnd.IdleTimeout::class, replayed.describe())
        assertTrue(ended.at <= MOVE_AT + IDLE + 1.seconds, replayed.describe())
        val moved = replayed.pathMarks.first { it.phase == "Moved" }.at
        val abandoned = replayed.pathMarks.first { it.phase == "ProbeFailed" }.at - moved
        assertTrue(abandoned <= FIRST_ABANDON, "the first validation was abandoned $abandoned after the move: ${replayed.pathMarks}")
        // The new path's probes: the old socket keeps sending the connection's data, in datagrams as small, beside them.
        val probes =
            replayed.clientSends.indices.count {
                replayed.clientSends[it] >= MOVE_AT && replayed.clientSizes[it] == PATH_PROBE && replayed.clientSendsMoved[it]
            }
        assertTrue(probes <= MOST_PROBES, "$probes path probes over the $IDLE the dead path was tried: ${replayed.pathMarks}")
        val failed = replayed.pathMarks.filter { it.phase == "ProbeFailed" }.map { it.at }
        for (challenge in replayed.pathMarks.filter { it.phase == "Challenged" }.map { it.at }) {
            val tooLate = failed.firstOrNull { it >= challenge && it - challenge < INITIAL_RTT }
            assertTrue(tooLate == null, "a challenge at $challenge could not be answered before the abandonment at $tooLate")
        }
    }

    private fun flowingAfterMove(): List<LinkWindow> =
        listOf(
            LinkWindow.Flowing(Duration.ZERO, MOVE_AT - FADE, ONE_WAY, NONE, NONE),
            LinkWindow.Outage(MOVE_AT - FADE, MOVE_AT),
            LinkWindow.Flowing(MOVE_AT, RUN_FOR, ONE_WAY, NONE, NONE),
        )

    private fun move(link: List<LinkWindow>): Conditions =
        Conditions(
            name = "Wi-Fi to cellular from another address, 80 ms each way",
            source = "synthetic",
            family = Family.V4,
            evidence = Evidence.BothEnds,
            start = NetUp(NetHandle(NetKind.Wifi, 1), Validation.Validated),
            echoEvery = 200.milliseconds,
            idleTimeout = IDLE,
            link = link,
            os =
                listOf(
                    OsEvent.Up(MOVE_AT, NetUp(NetHandle(NetKind.Cellular, 1), Validation.Validated)),
                    OsEvent.Route(MOVE_AT, RouteFrom.Other("198.51.100.1")),
                ),
            runFor = RUN_FOR,
            echoBytes = 2_000,
        )

    private companion object {
        val MOVE_AT = 5.seconds
        val FADE = 300.milliseconds
        val IDLE = 30.seconds
        val RUN_FOR = MOVE_AT + IDLE + 5.seconds
        val ONE_WAY = DelayRange(80.milliseconds, 80.milliseconds)
        val NONE = PerMille(0)

        /** How many answers in a row are lost, and by when the client has migrated: at the next question's answer, and a pass. */
        val MIGRATED_BY =
            listOf(
                1 to 640.milliseconds,
                3 to 3_540.milliseconds,
                4 to 3_540.milliseconds,
                5 to 5_750.milliseconds,
                6 to 5_790.milliseconds,
                8 to 11_840.milliseconds,
            )

        /** Three of the new path's PTO, 1,024 ms, and a pass. */
        val FIRST_ABANDON = 3_100.milliseconds
        const val PATH_PROBE = 1200

        /** Over the idle timeout: the waits double within a validation and between them. */
        const val MOST_PROBES = 10

        /** RFC 9002's kInitialRtt: the round trip of a path with no sample. */
        val INITIAL_RTT = 333.milliseconds
    }
}
