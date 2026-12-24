package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.testing.HandClock
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A finish owed ([Owed], left in the sender's line when the sender is held) beside sending calls: every finish owed runs
 * exactly once, never while another call holds the sender, and the sender is free when the calls are all done. The audit
 * is the count: finishes asked for, finishes run.
 */
abstract class SenderGateOwedModel(
    private val owing: Boolean,
) {
    private val gate = SenderGate(HandClock().clocks())
    private val inside = AtomicInteger(0)
    private val overlapped = AtomicInteger(0)
    private val asked = AtomicInteger(0)
    private val ran = AtomicInteger(0)

    @Operation
    fun send() {
        if (gate.claim() == SenderClaim.Busy) return
        try {
            enter()
        } finally {
            inside.decrementAndGet()
            gate.release()
        }
    }

    @Operation
    fun finishOwed() {
        asked.incrementAndGet()
        if (gate.claim() == SenderClaim.Busy && (!owing || gate.claimOrOwe(Owed(::finish)) == SenderClaim.Busy)) return
        try {
            finish()
        } finally {
            gate.release()
        }
    }

    private fun finish() {
        enter()
        ran.incrementAndGet()
        inside.decrementAndGet()
    }

    private fun enter() {
        if (inside.incrementAndGet() != 1) overlapped.incrementAndGet()
    }

    @Validate
    fun validate() {
        check(overlapped.get() == 0) { "a call ran while another held the sender" }
        check(ran.get() == asked.get()) { "${asked.get()} finishes owed, ${ran.get()} run" }
        check(gate.now() === OutboxSender.Free) { "the sender is not free at the end: ${gate.now()}" }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(SenderGateOwedSpec::class.java)
            .threads(3)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
}

class SenderGateOwedLincheckTest : SenderGateOwedModel(owing = true) {
    @Test
    fun everyFinishOwedRunsOnceAloneAndTheSenderEndsFree() {
        options().check(this::class)
    }
}

/** The control: a finish refused as busy is dropped, as it was. The model must catch it. */
class SenderGateOwedDroppedLincheckTest : SenderGateOwedModel(owing = false) {
    @Test
    fun theModelCatchesAFinishDroppedAsBusy() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class SenderGateOwedSpec {
    fun send() = Unit

    fun finishOwed() = Unit
}
