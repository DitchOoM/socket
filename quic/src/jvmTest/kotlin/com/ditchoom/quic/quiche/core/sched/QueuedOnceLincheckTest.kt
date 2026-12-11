package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.transport.loop.InboxItem
import com.ditchoom.transport.loop.WorkInbox
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * A stream receiver's read-again work, handed by its lane after each call and by the loop when send room is made, shares
 * its connection's [WorkInbox] with a writer's feeds. The audit, after a final drain: no other item was lost, and the
 * reused item ran once for each time it was queued.
 */
class QueuedOnceLincheckTest {
    private class Item : InboxItem<Item>() {
        override fun self() = this
    }

    private val inbox = WorkInbox<Item, ConnEnd>()
    private val reused = Item()
    private val again = QueuedOnce(reused)
    private val queued = AtomicInteger()
    private var reusedRan = 0
    private var othersPushed = 0
    private var othersRan = 0

    private fun queue(item: Item) {
        inbox.push(item)
        queued.incrementAndGet()
    }

    @Operation(nonParallelGroup = "lane")
    fun handFromLane() = again.hand(::queue)

    @Operation(nonParallelGroup = "loop")
    fun handFromLoop() = again.hand(::queue)

    @Operation(nonParallelGroup = "writer")
    fun pushOther() {
        othersPushed++
        inbox.push(Item())
    }

    @Operation(nonParallelGroup = "loop")
    fun drain() {
        inbox.drain(::run)
    }

    /** After every thread has finished: a last drain, then the counts. */
    @Validate
    fun validate() {
        inbox.drain(::run)
        check(othersRan == othersPushed && reusedRan == queued.get()) {
            "others $othersRan of $othersPushed ran; reused $reusedRan of ${queued.get()}"
        }
    }

    private fun run(item: Item) {
        if (item !== reused) return run { othersRan++ }
        again.running()
        reusedRan++
    }

    @Test
    fun aReusedItemIsQueuedOnceAndNothingBeneathItIsLost() {
        ModelCheckingOptions()
            .sequentialSpecification(QueuedOnceSpec::class.java)
            .threads(3)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .check(this::class)
    }
}

class QueuedOnceSpec {
    fun handFromLane() = Unit

    fun handFromLoop() = Unit

    fun pushOther() = Unit

    fun drain() = Unit
}
