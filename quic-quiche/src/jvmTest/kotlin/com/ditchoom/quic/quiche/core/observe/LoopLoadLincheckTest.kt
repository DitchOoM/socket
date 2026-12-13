package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A loop's thread publishes its load windows and any thread reads them, as a window and the time it closed. Whatever the
 * interleaving, a reader whose time is within [LoopLoad.STALE_NANOS] of every window closed must read none idle: the loop is
 * not parked. [violated] says whether it read one, so the sequential specification is that none ever does.
 */
internal abstract class LoopLoadRaceHarness {
    protected val load = LoopLoad()
    private var published = 0

    protected abstract fun publish(
        window: LoopWindow,
        at: Long,
    )

    @Operation(nonParallelGroup = "loop")
    fun close() {
        published++
        publish(LoopWindow.of(published.toLong(), 1_000, 1_000), FIRST_CLOSE + published * 1_000_000L)
    }

    @Operation
    fun violated(): Boolean {
        val read = load.window(READ_AT)
        // A window closed has the busy share it was given; an idle one is the gap's, with none.
        return read.number != 0L && read.busyPermille == 0
    }

    companion object {
        const val FIRST_CLOSE = 100_000_000L
        const val READ_AT = FIRST_CLOSE + 10_000_000L

        fun check(harness: Class<out LoopLoadRaceHarness>) {
            ModelCheckingOptions()
                .sequentialSpecification(LoopLoadSpec::class.java)
                .threads(3)
                .actorsPerThread(3)
                .actorsBefore(0)
                .actorsAfter(0)
                .iterations(LincheckBudget.scaled(40))
                .invocationsPerIteration(LincheckBudget.scaled(3_000))
                .check(harness)
        }
    }
}

internal class LoopLoadLincheckTest : LoopLoadRaceHarness() {
    override fun publish(
        window: LoopWindow,
        at: Long,
    ) = load.publish(window, at)

    @Test
    fun aReaderNeverTakesTheWindowJustClosedForAStaleOne() = check(this::class.java)
}

/** The control: the window stored before its time. The model must catch the reader that sees the new window with the old time. */
internal class LoopLoadReverseOrderLincheckControl : LoopLoadRaceHarness() {
    override fun publish(
        window: LoopWindow,
        at: Long,
    ) {
        load.storeWindow(window)
        load.storeClosedAt(at)
    }

    @Test
    fun theModelCatchesAWindowStoredBeforeItsTime() {
        assertFailsWith<Throwable> { check(this::class.java) }
    }
}

class LoopLoadSpec {
    fun close() = Unit

    fun violated() = false
}
