package com.ditchoom.http.client

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The hand-over of an attempt's content, model checked: the lane handing it over and the caller leaving, from any
 * threads, are linearizable against the same calls run in order, where exactly one of them is told to release. Neither
 * told (a leak) or both told (a double release) has no such order and fails.
 */
class HandoverModel {
    private val handover = Handover()
    private val turn = handover.begin()

    @Operation
    fun laneReleases(): Boolean = handover.finish(turn) == Admission.Left

    @Operation
    fun callerReleases(): Boolean = handover.leave(turn)

    @Operation
    fun isLeft(): Boolean = handover.admit(turn) == Admission.Left
}

/** Control: the turn read and then written, so a lane handing over and a caller leaving can both see the lane's turn. */
class ReadThenWriteHandoverModel {
    private val turn = AtomicInteger(0)

    @Operation
    fun laneReleases(): Boolean {
        when (turn.get()) {
            0 -> turn.set(1)
            3 -> {
                turn.set(4)
                return true
            }
        }
        return false
    }

    @Operation
    fun callerReleases(): Boolean {
        when (turn.get()) {
            0 -> turn.set(3)
            1 -> {
                turn.set(2)
                return true
            }
        }
        return false
    }

    @Operation
    fun isLeft(): Boolean = turn.get() >= 3
}

private fun options() =
    ModelCheckingOptions()
        .iterations(60)
        .invocationsPerIteration(2_000)
        .threads(2)
        .actorsPerThread(2)
        .actorsBefore(0)
        .actorsAfter(1)

class HandoverLincheckTest {
    @Test
    fun exactlyOneSideIsToldToRelease() = options().check(HandoverModel::class.java)
}

class ReadThenWriteHandoverLincheckTest {
    @Test
    fun theControlTellsNeitherSideAndIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(ReadThenWriteHandoverModel::class.java) }
    }
}
