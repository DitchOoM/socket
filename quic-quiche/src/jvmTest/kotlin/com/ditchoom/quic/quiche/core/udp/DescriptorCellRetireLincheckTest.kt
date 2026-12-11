package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * [DescriptorCell.retire] as a server's table uses it: senders call through the cell while the loop retires it, and the
 * loop never waits. The audit: no call runs on the descriptor after its close, and a retired cell's descriptor is
 * closed exactly once, after the last call left, by whichever side left last; a cell never retired is never closed.
 */
class DescriptorCellRetireLincheckTest {
    private val closes = AtomicInteger()
    private val retires = AtomicInteger()
    private val violations = AtomicInteger()
    private val cell = DescriptorCell(FD) { closed(it) }

    @Operation
    fun sendOne() = send()

    @Operation
    fun sendTwo() = send()

    @Operation(nonParallelGroup = "loop")
    fun retire() {
        retires.incrementAndGet()
        cell.retire()
    }

    @Validate
    fun validate() {
        val expected = if (retires.get() > 0) 1 else 0
        check(violations.get() == 0) { "a call ran on a closed descriptor" }
        check(closes.get() == expected) { "closed ${closes.get()} times after ${retires.get()} retires" }
    }

    private fun send() {
        cell.use({ fd -> if (fd != FD || closes.get() != 0) violations.incrementAndGet() }, { }, { })
    }

    private fun closed(fd: Int) {
        if (fd != FD) violations.incrementAndGet()
        closes.incrementAndGet()
    }

    @Test
    fun aRetiredDescriptorClosesOnceAfterTheLastCallAndTheLoopNeverWaits() {
        ModelCheckingOptions()
            .sequentialSpecification(DescriptorCellRetireSpec::class.java)
            .threads(3)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .check(this::class)
    }

    private companion object {
        const val FD = 41
    }
}

class DescriptorCellRetireSpec {
    fun sendOne() = Unit

    fun sendTwo() = Unit

    fun retire() = Unit
}
