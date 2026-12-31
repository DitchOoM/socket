package com.ditchoom.tcp

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A handshake's caller leaves while the handshake's thread returns, over the real [HandshakeLane] and its [HandshakeLane.Seat]. In every order
 * the seat is free again, once, and no thread is counted as left behind that has returned: such a count would close the lane for good.
 *
 * [LooksAtTheThreadModel] is the control: a caller that looks whether the thread runs and counts it a step later. It must fail.
 */
abstract class HandshakeLaneModel {
    protected abstract fun leave()

    protected abstract fun threadReturns()

    protected abstract fun leftBehind(): Int

    /** How many callers get a seat now. */
    protected abstract fun seatsFree(): Int

    @Operation
    fun theCallerLeaves() = leave()

    @Operation(runOnce = true)
    fun itsThreadReturns() = threadReturns()

    @Validate
    fun theSeatIsFreeAndNoThreadIsCounted() {
        check(leftBehind() == 0) { "${leftBehind()} threads count as left behind, and none runs" }
        val free = seatsFree()
        check(free == SEATS) { "$free of $SEATS seats are free" }
    }

    protected companion object {
        const val SEATS = 2
    }
}

class RealHandshakeLaneModel : HandshakeLaneModel() {
    private val lane = HandshakeLane(callers = SEATS)
    private val got = AtomicInteger()
    private lateinit var seat: HandshakeLane.Seat

    init {
        ask { seat = it }
    }

    private suspend fun admitted(): HandshakeLane.Seat = lane.admit()

    private fun ask(then: (HandshakeLane.Seat) -> Unit) {
        val call: suspend () -> HandshakeLane.Seat = ::admitted
        call.startCoroutine(Continuation(EmptyCoroutineContext) { then(it.getOrThrow()) })
    }

    override fun leave() = seat.callerLeft()

    override fun threadReturns() = seat.threadReturned()

    override fun leftBehind(): Int = lane.leftBehind

    override fun seatsFree(): Int {
        repeat(SEATS + 1) { ask { got.incrementAndGet() } }
        return got.get()
    }
}

/** The handshake gives its seat back to wait for its peer and takes the next one, while its caller leaves ([HandshakeLane.Turns]). */
class RealHandshakeTurnsModel : HandshakeLaneModel() {
    private val lane = HandshakeLane(callers = SEATS)
    private val got = AtomicInteger()
    private lateinit var turns: HandshakeLane.Turns

    init {
        run { turns = lane.Turns(lane.admit()) }
    }

    private fun run(block: suspend () -> Unit) = block.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })

    override fun leave() = turns.callerLeft()

    override fun threadReturns() {
        run { turns.away { } }
        turns.threadReturned()
    }

    override fun leftBehind(): Int = lane.leftBehind

    override fun seatsFree(): Int {
        repeat(SEATS + 1) {
            run {
                lane.admit().let { }
                got.incrementAndGet().let { }
            }
        }
        return got.get()
    }
}

class LooksAtTheThreadModel : HandshakeLaneModel() {
    private val returned = AtomicInteger()
    private val left = AtomicInteger()

    override fun leave() {
        if (returned.get() == 0) left.set(1)
    }

    override fun threadReturns() {
        returned.set(1)
        left.set(0)
    }

    override fun leftBehind(): Int = left.get()

    override fun seatsFree(): Int = SEATS
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(HandshakeLaneModel::theCallerLeaves)
                    actor(HandshakeLaneModel::theCallerLeaves)
                }
                thread { actor(HandshakeLaneModel::itsThreadReturns) }
            }
        }

class HandshakeLaneLincheckTest {
    @Test
    fun aSeatIsFreeAgainAndNoThreadIsCountedForGood() = options().check(RealHandshakeLaneModel::class.java)

    @Test
    fun soAreTheSeatsOfAHandshakeThatWaitedInBetween() = options().check(RealHandshakeTurnsModel::class.java)
}

class LooksAtTheThreadLincheckTest {
    @Test
    fun aThreadCountedAfterItReturnedIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(LooksAtTheThreadModel::class.java) }
        assertContains(found.stackTraceToString(), "count as left behind")
    }
}
