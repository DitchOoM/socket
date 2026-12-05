package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.loop.InboxItem
import com.ditchoom.socket.loop.WorkInbox
import com.ditchoom.socket.quic.LincheckBudget
import com.ditchoom.socket.quic.core.life.ConnEnd
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * [WorkInbox] whose consumer's run throws on some items, with two producers pushing meanwhile: the items a throwing
 * drain took go back beneath what was pushed since. The audit, after a final drain: every item ran exactly once, and
 * each producer's items ran in the order it pushed them.
 */
class WorkInboxRequeueLincheckTest {
    private class Item(
        val producer: Int,
        val sequence: Int,
    ) : InboxItem<Item>() {
        override fun self() = this
    }

    private val inbox = WorkInbox<Item, ConnEnd>()
    private val pushed = IntArray(PRODUCERS)
    private val lastRun = IntArray(PRODUCERS) { -1 }
    private val ran = AtomicInteger()
    private val violations = AtomicInteger()

    @Operation(nonParallelGroup = "producer0")
    fun pushFromFirst() = push(0)

    @Operation(nonParallelGroup = "producer1")
    fun pushFromSecond() = push(1)

    @Operation(nonParallelGroup = "consumer")
    fun drain() {
        try {
            inbox.drain(::run)
        } catch (planted: Planted) {
            Unit
        }
    }

    /** After every thread has finished: drains until nothing is left, then the count. */
    @Validate
    fun validate() {
        while (!inbox.looksEmpty()) drain()
        check(violations.get() == 0 && ran.get() == pushed.sum())
    }

    private fun push(producer: Int) {
        inbox.push(Item(producer, pushed[producer]++))
    }

    /** Runs [item] once; every even-numbered item of the first producer throws once it has run. */
    private fun run(item: Item) {
        if (item.sequence != lastRun[item.producer] + 1) violations.incrementAndGet()
        lastRun[item.producer] = item.sequence
        ran.incrementAndGet()
        if (item.producer == 0 && item.sequence % 2 == 0) throw Planted()
    }

    private class Planted : RuntimeException()

    @Test
    fun itemsATakenRunThrewOnRunOnceInTheirProducersOrder() {
        ModelCheckingOptions()
            .sequentialSpecification(WorkInboxRequeueSpec::class.java)
            .threads(3)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .check(this::class)
    }

    private companion object {
        const val PRODUCERS = 2
    }
}

class WorkInboxRequeueSpec {
    fun pushFromFirst() = Unit

    fun pushFromSecond() = Unit

    fun drain() = Unit
}
