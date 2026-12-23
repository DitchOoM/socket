@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOfRun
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
    private val inbox = PieceInbox()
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

class PieceInboxLeaveLincheckTest {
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
