package com.ditchoom.io

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.launch
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * Elements arrive, two takers wait for one each and keep it, and somebody cancels one of them or closes. The takers run where they are resumed,
 * after the look at their cancellation that every dispatched coroutine makes, so the model checker orders each of their steps. In the end every element was taken once or is still there, and no taker sleeps beside one or after the close.
 */
abstract class TakersModel {
    private object Here : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = block.run()
    }

    /** Where a taker is: a taker that still [Waits] when all is over sleeps. */
    protected enum class Taker { NotThere, Waits, HasOne, WasCancelled, HeardTheClose }

    private val offered = AtomicInteger()
    private val closed = AtomicInteger()
    private val takers = List(2) { AtomicReference(Taker.NotThere) }
    private val jobs = arrayOfNulls<Job>(2)
    private var left = 0

    /** Takes one, in a frame of its own, which has to call [stay] last. */
    protected abstract suspend fun takeOne(taker: AtomicReference<Taker>)

    /**
     * The frame that waited never ends: kotlinx ends one with a short spin while another thread is still on its way out of it, and the model
     * checker takes that for a hang.
     */
    protected suspend fun stay() = suspendCoroutine<Unit> { }

    protected abstract fun put(): Boolean

    protected abstract fun end()

    /** What is still there, taken out without waiting. */
    protected abstract fun rest(): Int

    private fun waits(me: Int) {
        takers[me].set(Taker.Waits)
        jobs[me] = CoroutineScope(Here).launch(start = CoroutineStart.UNDISPATCHED) { takeOne(takers[me]) }
    }

    @Operation(runOnce = true)
    fun oneWaits() = waits(0)

    @Operation(runOnce = true)
    fun anotherWaits() = waits(1)

    @Operation
    fun offer() {
        if (put()) offered.incrementAndGet()
    }

    @Operation(runOnce = true)
    fun cancelOne() = jobs[0]?.cancel() ?: Unit

    @Operation(runOnce = true)
    fun close() {
        end()
        closed.set(1)
    }

    /** After everything else. */
    @Operation(runOnce = true)
    fun settle() {
        left = rest()
    }

    @Validate
    fun everyElementHasOneOwner() {
        val owned = left + takers.count { it.get() == Taker.HasOne }
        val asleep = takers.any { it.get() == Taker.Waits }
        check(owned == offered.get()) { "an element was lost: ${offered.get()} came, and $owned have an owner" }
        check(left == 0 || !asleep) { "an element waits, and so does a taker" }
        check(closed.get() == 0 || !asleep) { "a taker sleeps after the close" }
    }
}

class UnclaimedModel : TakersModel() {
    private val here = Unclaimed<Int>()

    override suspend fun takeOne(taker: AtomicReference<Taker>) {
        try {
            here.take()
            taker.set(Taker.HasOne)
        } catch (_: ClosedReceiveChannelException) {
            taker.set(Taker.HeardTheClose)
        } catch (_: CancellationException) {
            taker.set(Taker.WasCancelled)
        }
        stay()
        error("it stays")
    }

    override fun put(): Boolean = here.offer(1) == Offered.Kept

    override fun end() = here.close()

    override fun rest(): Int {
        var count = 0
        while (here.poll({ true }, { false })) count++
        return count
    }
}

/** Control: a channel, whose waiter is handed the element. */
class HandedOverModel : TakersModel() {
    private val channel = Channel<Int>(Channel.UNLIMITED)

    override suspend fun takeOne(taker: AtomicReference<Taker>) {
        try {
            channel.receive()
            taker.set(Taker.HasOne)
        } catch (_: ClosedReceiveChannelException) {
            taker.set(Taker.HeardTheClose)
        } catch (_: CancellationException) {
            taker.set(Taker.WasCancelled)
        }
        stay()
        error("it stays")
    }

    override fun put(): Boolean = channel.trySend(1).isSuccess

    override fun end() {
        channel.close()
    }

    override fun rest(): Int {
        var count = 0
        while (channel.tryReceive().isSuccess) count++
        return count
    }
}

/** Control: a waiter that is cancelled as word reaches it keeps it to itself. */
class WordKeptModel : TakersModel() {
    private val channel = Channel<Int>(Channel.UNLIMITED)
    private val word = Channel<Unit>(Channel.CONFLATED)

    override suspend fun takeOne(taker: AtomicReference<Taker>) {
        try {
            while (channel.tryReceive().isFailure) word.receive()
            taker.set(Taker.HasOne)
        } catch (_: ClosedReceiveChannelException) {
            taker.set(Taker.HeardTheClose)
        } catch (_: CancellationException) {
            taker.set(Taker.WasCancelled)
        }
        stay()
        error("it stays")
    }

    override fun put(): Boolean = channel.trySend(1).isSuccess.also { word.trySend(Unit) }

    override fun end() {
        channel.close()
        word.close()
    }

    override fun rest(): Int {
        var count = 0
        while (channel.tryReceive().isSuccess) count++
        return count
    }
}

class UnclaimedLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(0)
            .minimizeFailedScenario(false)
            .addCustomScenario {
                initial {
                    actor(TakersModel::oneWaits)
                    actor(TakersModel::anotherWaits)
                }
                parallel {
                    thread { actor(TakersModel::offer) }
                    thread { actor(TakersModel::cancelOne) }
                }
                post { actor(TakersModel::settle) }
            }.addCustomScenario {
                initial {
                    actor(TakersModel::oneWaits)
                    actor(TakersModel::anotherWaits)
                }
                parallel {
                    thread {
                        actor(TakersModel::offer)
                        actor(TakersModel::offer)
                    }
                    thread {
                        actor(TakersModel::cancelOne)
                        actor(TakersModel::close)
                    }
                }
                post { actor(TakersModel::settle) }
            }.invocationsPerIteration(2_000)

    /** Both looked and found nothing, and two elements come before they wait. */
    private fun beginningToWait() =
        ModelCheckingOptions()
            .iterations(0)
            .minimizeFailedScenario(false)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(TakersModel::offer)
                        actor(TakersModel::offer)
                    }
                    thread { actor(TakersModel::oneWaits) }
                    thread { actor(TakersModel::anotherWaits) }
                }
                post { actor(TakersModel::settle) }
            }.invocationsPerIteration(4_000)

    @Test
    fun everyElementHasOneOwnerAndNoTakerIsForgotten() = options().check(UnclaimedModel::class.java)

    @Test
    fun aTakerThatBeginsToWaitIsNotForgotten() = beginningToWait().check(UnclaimedModel::class.java)

    @Test
    fun aChannelLosesTheOneOnItsWay() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(HandedOverModel::class.java) }
        assertContains(failure.message.orEmpty(), "an element was lost")
    }

    @Test
    fun wordThatACancelledTakerKeepsLeavesTheOtherAsleep() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(WordKeptModel::class.java) }
        assertContains(failure.message.orEmpty(), "an element waits, and so does a taker")
    }
}
