package com.ditchoom.socket.loop

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A descriptor as Linux's `EpollChannel` guards it: a send is counted, then let in by the gate; a caller who gives up its
 * write closes the gate, waits until no send is counted, and frees the memory the send may have been reading.
 */
abstract class DescriptorModel {
    internal val gate = DescriptorGate()
    internal val sending = AtomicInteger()
    private val closed = AtomicInteger()
    private val memory = AtomicInteger()
    private val faults = AtomicInteger()

    @Operation
    open fun send() {
        sending.incrementAndGet()
        useWhileCounted()
        sending.decrementAndGet()
    }

    internal fun useWhileCounted() {
        if (!gate.enter()) return
        insideTheCall()
        leave()
    }

    internal fun insideTheCall() {
        if (closed.get() != 0) faults.incrementAndGet()
        if (memory.get() != 0) faults.incrementAndGet()
    }

    internal open fun leave() {
        if (gate.leave()) closed.incrementAndGet()
    }

    @Operation
    fun close() = shut()

    internal open fun shut() {
        if (gate.close()) closed.incrementAndGet()
    }

    internal fun closeNumber() = closed.incrementAndGet()

    @Operation(nonParallelGroup = "owner")
    fun giveUpAndFree() {
        shut()
        if (sending.get() == 0) memory.set(1)
    }

    @Validate
    fun neverUnderACallAndOnce() {
        check(faults.get() == 0) { "a call used a number closed, or memory freed, under it" }
        check(gate.isOpen || closed.get() == 1) { "the number was closed ${closed.get()} times" }
    }
}

class GuardedDescriptor : DescriptorModel()

/** The gate first, the count after: the one who gives up sees no send, and the send reads what it freed. */
class CountedInsideTheGate : DescriptorModel() {
    override fun send() {
        if (!gate.enter()) return
        sending.incrementAndGet()
        insideTheCall()
        sending.decrementAndGet()
        leave()
    }
}

/** A close that closes the number at once, whoever is inside. */
class ClosedAtOnce : DescriptorModel() {
    private val shuts = AtomicInteger()

    override fun shut() {
        gate.close()
        if (shuts.getAndIncrement() == 0) closeNumber()
    }

    override fun leave() {
        gate.leave()
    }
}

class DescriptorGateLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(LincheckBudget.scaled(10_000))
            .addCustomScenario {
                parallel {
                    thread {
                        actor(DescriptorModel::send)
                        actor(DescriptorModel::send)
                    }
                    thread { actor(DescriptorModel::giveUpAndFree) }
                    thread { actor(DescriptorModel::close) }
                }
            }

    @Test
    fun theNumberIsClosedOnceAndNeitherItNorTheMemoryGoesUnderACall() = options().check(GuardedDescriptor::class.java)

    @Test
    fun aSendCountedInsideTheGateReadsFreedMemory() = fails(CountedInsideTheGate::class.java)

    @Test
    fun aNumberClosedAtOnceIsClosedUnderACall() = fails(ClosedAtOnce::class.java)

    private fun fails(model: Class<out DescriptorModel>) {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(model) }
        assertContains(failure.message.orEmpty(), "under it")
    }
}
