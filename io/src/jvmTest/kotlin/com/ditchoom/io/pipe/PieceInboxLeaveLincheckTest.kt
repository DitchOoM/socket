@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.VirtualClock
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * The lane delivers two pieces while the reader leaves, twice, from two other threads (a caller that gave up, and its stream's end): whatever
 * the order, each piece is closed once, by the one who finds it.
 */
internal class LeaveDuringDeliveryModel {
    private val inbox = PieceInbox(VirtualClock())
    private val closed = AtomicInteger(0)
    private val delivered = AtomicInteger(0)
    private val left = AtomicInteger(0)

    @Operation
    fun deliver() {
        val bytes = BufferFactory.managed().allocate(1.bytes)
        bytes.writeByte(1)
        bytes.resetForRead()
        inbox.deliver(byteSegmentsOfRun(bytes, RunRelease { closed.incrementAndGet() }))
        delivered.incrementAndGet()
    }

    @Operation
    fun leave() {
        inbox.leave()
        left.incrementAndGet()
    }

    @Validate
    fun validate() {
        if (left.get() == 0) return
        check(closed.get() == delivered.get()) { "${delivered.get()} delivered, ${closed.get()} closed" }
    }
}

/** All that happens to an inbox at once: a piece is closed by its reader or by the one who finds it, once, and none is left in the queue. */
internal class InboxAtItsEndModel {
    private val inbox = PieceInbox(VirtualClock())
    private val closed = AtomicInteger(0)
    private val delivered = AtomicInteger(0)
    private val left = AtomicInteger(0)

    init {
        repeat(2) { deliver() }
    }

    @Operation
    fun deliver() {
        val bytes = BufferFactory.managed().allocate(1.bytes)
        bytes.writeByte(1)
        bytes.resetForRead()
        inbox.deliver(byteSegmentsOfRun(bytes, RunRelease { closed.incrementAndGet() }))
        delivered.incrementAndGet()
    }

    @Operation
    fun end() = inbox.ended(End.PeerFinished)

    @Operation
    fun take() {
        val piece = inbox.pop()
        if (piece != PieceQueue.NONE) byteSegmentsOf(piece).close()
    }

    @Operation
    fun leave() {
        inbox.leave()
        left.incrementAndGet()
    }

    @Validate
    fun validate() {
        if (left.get() == 0) return
        check(closed.get() == delivered.get()) { "${delivered.get()} delivered, ${closed.get()} closed" }
    }
}

class PieceInboxLeaveLincheckTest {
    @Test
    fun aTakeALeaveAndTheLastOfTheLaneCloseEachPieceOnce() {
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(5000)
            .addGuarantee(forClasses { it.startsWith("com.ditchoom.buffer.") }.allMethods().ignore())
            .addCustomScenario {
                parallel {
                    thread {
                        actor(InboxAtItsEndModel::take)
                        actor(InboxAtItsEndModel::take)
                    }
                    thread { actor(InboxAtItsEndModel::leave) }
                    thread {
                        actor(InboxAtItsEndModel::deliver)
                        actor(InboxAtItsEndModel::end)
                    }
                }
            }.check(InboxAtItsEndModel::class.java)
    }

    @Test
    fun aPieceDeliveredAsTheReaderLeavesIsClosedOnce() {
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(5000)
            // The process's table of segments is not under test, and picks its slots by thread.
            .addGuarantee(forClasses { it.startsWith("com.ditchoom.buffer.") }.allMethods().ignore())
            .addCustomScenario {
                parallel {
                    thread {
                        actor(LeaveDuringDeliveryModel::deliver)
                        actor(LeaveDuringDeliveryModel::deliver)
                    }
                    thread { actor(LeaveDuringDeliveryModel::leave) }
                    thread { actor(LeaveDuringDeliveryModel::leave) }
                }
            }.check(LeaveDuringDeliveryModel::class.java)
    }
}
