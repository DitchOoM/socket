@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.trace

import com.ditchoom.io.Clocks
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.trace.TraceEvent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.nanoseconds

/** The holders of one connection's recording, and how often it was over. */
interface RecordingHolders {
    /** One more; false where the recording was over. */
    fun another(): Boolean

    fun anotherLetsGo()

    fun firstLetsGo()

    /** Everything has finished: how often the recording's sink heard that its connection is over. */
    fun ends(): Int
}

/**
 * A connect gives its connection a part of its own in the recording ([another]) while its caller may leave and let go of the first ([letGo]).
 * [audit]: whatever the order, the connection is over once, when the last of them has let go.
 */
abstract class TraceHoldersModel(
    private val holders: RecordingHolders,
) {
    private var held = 0
    private val first = AtomicInteger(1)

    @Operation(nonParallelGroup = "connection")
    fun another() {
        if (holders.another()) held++
    }

    @Operation(nonParallelGroup = "connection")
    fun anotherLetsGo() {
        if (held == 0) return
        held--
        holders.anotherLetsGo()
    }

    @Operation
    fun letGo() {
        if (first.compareAndSet(1, 0)) holders.firstLetsGo()
    }

    @Validate
    fun audit() {
        letGo()
        while (held > 0) anotherLetsGo()
        val ends = holders.ends()
        check(ends == 1) { "the connection was over $ends times" }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(1_000))
            .threads(2)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)
            .addGuarantee(forClasses { it.startsWith("com.ditchoom.buffer.") }.allMethods().ignore())
}

/** The parts themselves, in a queue whose sorting runs once everything else has finished. */
private class Parts : RecordingHolders {
    private object Later : CoroutineDispatcher() {
        val waiting = ConcurrentLinkedQueue<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            waiting += block
        }

        fun run() {
            while (true) (waiting.poll() ?: return).run()
        }
    }

    private val overs = AtomicInteger()
    private val queue =
        TraceDeliveryQueue(Later.also { it.waiting.clear() }, Clocks.System, nativeBytes(16), 2, over = { overs.incrementAndGet() })
    private val first = TraceMemory.Part(LiveTraces.Live(memoryOfItsOwn(), Clocks.System, queue))
    private val others = ArrayDeque<TraceMemory>()
    private val lane: TraceLane

    init {
        val sink = first.sinkFor { } as OffLoopTraceSink
        sink.emit(TraceEvent.TimerFired(1.nanoseconds))
        Later.run()
        lane = (sink.seat.load() as Seat.At).lane
    }

    override fun another(): Boolean =
        when (val held = first.another()) {
            is TraceMemory.Another.One -> others.add(held.memory)
            TraceMemory.Another.Over -> false
        }

    override fun anotherLetsGo() = others.removeFirst().letGo()

    override fun firstLetsGo() = first.letGo()

    override fun ends(): Int {
        Later.run()
        check(overs.get() == 1) { "the memory went back ${overs.get()} times" }
        // One connection was counted in, and each end counts one out.
        return 1 - lane.connections.load()
    }
}

/** The control's holders: whoever comes counts itself in, whether anyone is left or not. */
private class CountedInAnyway : RecordingHolders {
    private val holders = AtomicInteger(1)
    private val ends = AtomicInteger()

    override fun another(): Boolean {
        holders.incrementAndGet()
        return true
    }

    override fun anotherLetsGo() = firstLetsGo()

    override fun firstLetsGo() {
        if (holders.decrementAndGet() == 0) ends.incrementAndGet()
    }

    override fun ends(): Int = ends.get()
}

class TraceHoldersLincheckTest : TraceHoldersModel(Parts()) {
    @Test
    fun aRecordingIsOverOnceWhateverTheOrderItsHoldersComeAndGo() = options().check(this::class)
}

/** The control: the model must catch a recording that is taken up again after its last holder let go. */
class TraceHoldersCountedInAnywayLincheckTest : TraceHoldersModel(CountedInAnyway()) {
    @Test
    fun theModelCatchesARecordingThatIsOverTwice() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}
