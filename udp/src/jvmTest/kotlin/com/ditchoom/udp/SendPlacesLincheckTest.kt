package com.ditchoom.udp

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * An Apple UDP link's sends, their completions and its close, over the real [SendPlaces] the link holds them by, with one place: whatever the
 * order, no more sends than there are places are under way, a loop that found none is woken once there is one, and the connection of a closed
 * link is cancelled once, with its last send done.
 *
 * [MarksFirstModel] is the control: a loop that says that it waits and does not look again. It must fail.
 */
internal abstract class SendPlacesModel {
    private val underWay = AtomicInteger()
    private val wrong = AtomicInteger()
    private val wakes = AtomicInteger()
    private val waited = AtomicInteger()
    private val cancels = AtomicInteger()
    private val closes = AtomicInteger()
    private val toComplete = AtomicInteger()

    protected val places =
        SendPlaces(
            most = 1,
            room = { wakes.incrementAndGet() },
            cancelled = {
                cancels.incrementAndGet()
                if (underWay.get() != 0) wrong.incrementAndGet()
            },
        )

    /** The loop found no place; whether nobody will wake it. */
    protected abstract fun full()

    @Operation(nonParallelGroup = "loop")
    fun sends() {
        if (places.take()) {
            if (underWay.incrementAndGet() > 1) wrong.incrementAndGet()
            toComplete.incrementAndGet()
        } else {
            waited.incrementAndGet()
            full()
        }
    }

    @Operation(nonParallelGroup = "loop", runOnce = true)
    fun closes() {
        closes.incrementAndGet()
        places.drain().let { }
    }

    /** The platform's thread. */
    @Operation
    fun completes() {
        while (true) {
            val left = toComplete.get()
            if (left == 0) return
            if (toComplete.compareAndSet(left, left - 1)) break
        }
        underWay.decrementAndGet()
        places.giveBack()
    }

    @Validate
    fun theLoopIsWokenAndTheConnectionCancelledOnce() {
        repeat(2) { completes() }
        check(wrong.get() == 0) { "too many sends under way, or a cancel under one" }
        check(waited.get() == wakes.get()) { "the loop waited ${waited.get()} times and was woken ${wakes.get()} times" }
        check(cancels.get() == closes.get()) { "cancelled ${cancels.get()} times" }
    }
}

internal class RealSendPlacesModel : SendPlacesModel() {
    override fun full() = places.full()
}

internal class MarksFirstModel : SendPlacesModel() {
    // As a loop that only waits: nothing is marked, so nobody wakes it.
    override fun full() = places.giveBack()
}

/**
 * The arrivals of a connection that keeps one at a time for its loop, over the real [ReceivePause]: whatever the order, every one is read, and
 * at most one receive is armed.
 *
 * [PausesLateModel] is the control: a callback that wakes the loop before it says that it paused. It must fail.
 */
internal abstract class ReceivePauseModel {
    private val left = AtomicInteger(MOST)
    private val waiting = AtomicInteger()
    private val armed = AtomicInteger(1)
    private val read = AtomicInteger()
    private val woken = AtomicInteger()
    private val wrong = AtomicInteger()
    private val pause = ReceivePause()

    private fun arm() {
        if (armed.incrementAndGet() > 1) wrong.incrementAndGet()
    }

    private fun wake() = woken.set(1)

    protected abstract fun pausedAndWoken(
        paused: () -> Unit,
        woken: () -> Unit,
    )

    @Operation(nonParallelGroup = "callback")
    fun arrives() {
        if (armed.get() == 0 || left.get() == 0) return
        armed.decrementAndGet()
        left.decrementAndGet()
        waiting.incrementAndGet()
        pausedAndWoken({ pause.arrived({ waiting.get() == 0 }, ::arm) }, ::wake)
    }

    @Operation(nonParallelGroup = "loop")
    fun reads() {
        if (woken.getAndSet(0) == 0) return
        while (waiting.get() > 0) {
            waiting.decrementAndGet()
            read.incrementAndGet()
        }
        pause.read({ waiting.get() == 0 }, ::arm)
    }

    @Validate
    fun everyArrivalIsRead() {
        repeat(MOST + 1) {
            reads()
            arrives()
        }
        check(wrong.get() == 0) { "two receives armed" }
        check(read.get() == MOST) { "read ${read.get()} of $MOST: nobody arms the next" }
    }

    private companion object {
        const val MOST = 3
    }
}

internal class RealReceivePauseModel : ReceivePauseModel() {
    override fun pausedAndWoken(
        paused: () -> Unit,
        woken: () -> Unit,
    ) {
        paused()
        woken()
    }
}

internal class PausesLateModel : ReceivePauseModel() {
    override fun pausedAndWoken(
        paused: () -> Unit,
        woken: () -> Unit,
    ) {
        woken()
        paused()
    }
}

private fun options() = ModelCheckingOptions().iterations(0).invocationsPerIteration(4_000)

private fun sends() =
    options().addCustomScenario {
        initial { actor(SendPlacesModel::sends) }
        parallel {
            thread {
                actor(SendPlacesModel::sends)
                actor(SendPlacesModel::closes)
            }
            thread { repeat(2) { actor(SendPlacesModel::completes) } }
        }
    }

private fun arrivals() =
    options().addCustomScenario {
        parallel {
            thread { repeat(2) { actor(ReceivePauseModel::arrives) } }
            thread { repeat(2) { actor(ReceivePauseModel::reads) } }
        }
    }

class SendPlacesLincheckTest {
    @Test
    fun aLoopThatWaitsIsWokenAndACloseWaitsForTheLast() = sends().check(RealSendPlacesModel::class.java)

    @Test
    fun everyArrivalIsRead() = arrivals().check(RealReceivePauseModel::class.java)
}

class SendPlacesControlLincheckTest {
    @Test
    fun aLoopThatNobodyWakesIsCaught() {
        assertFailsWith<LincheckAssertionError> { sends().check(MarksFirstModel::class.java) }.let { }
    }

    @Test
    fun aPauseSaidAfterTheWakeIsCaught() {
        assertFailsWith<LincheckAssertionError> { arrivals().check(PausesLateModel::class.java) }.let { }
    }
}
