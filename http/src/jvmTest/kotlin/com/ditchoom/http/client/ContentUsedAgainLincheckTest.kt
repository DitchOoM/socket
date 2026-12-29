@file:OptIn(InternalIoApi::class, InternalBufferApi::class, ExperimentalSansIoApi::class, EngineApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.RunRelease
import com.ditchoom.buffer.pool.byteSegmentsOfRun
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Renewal
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.outcome.End
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.VirtualClock
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/**
 * A read is under way; the content came and ended; the read goes on as its call ends and the next one begins with the same exchange. Each byte
 * of the first answer is given back once, and those of the next are nobody's but its own reader's: neither closed nor lent to the late read.
 */
internal abstract class ContentUsedAgainModel(
    /** How far the read came before its content did, and how it goes on: what it is answered. */
    began: (ScopedReads) -> Unit,
    private val goesOn: (ScopedReads) -> Any,
) {
    private val content = LentContent(BufferFactory.managed(), VirtualClock()).also { it.begins() }
    private val reads = content.scopedReads
    private val closedOfFirst = AtomicInteger(0)
    private val closedOfNext = AtomicInteger(0)
    private val foreign = AtomicInteger(0)
    private val renewed = AtomicInteger(0)
    private val left = AtomicInteger(0)
    private val over = AtomicInteger(0)

    init {
        began(reads)
        repeat(FIRST) { deliver(1, closedOfFirst) }
        content.ended(End.PeerFinished)
    }

    private fun deliver(
        value: Int,
        closed: AtomicInteger,
    ) {
        val bytes = BufferFactory.managed().allocate(1.bytes)
        bytes.writeByte(value.toByte())
        bytes.resetForRead()
        content.deliver(byteSegmentsOfRun(bytes, RunRelease { closed.incrementAndGet() }))
    }

    @Operation(runOnce = true)
    fun readGoesOn() {
        if (goesOn(reads) === reads) {
            if (reads.lent.readByte().toInt() == NEXT) foreign.incrementAndGet()
            reads.readDone()
        }
        over.set(1)
    }

    @Operation(runOnce = true)
    fun nextCall() {
        content.leave()
        left.set(1)
        if (content.renew() == Renewal.Renewed) {
            content.begins()
            deliver(NEXT, closedOfNext)
            renewed.set(1)
        }
    }

    @Validate
    fun everyByteIsItsOwnReaders() {
        check(foreign.get() == 0) { "the late read was lent a byte of the next answer" }
        check(closedOfNext.get() == 0) { "a byte of the next answer was closed under its reader" }
        if (left.get() == 1 && over.get() == 1) check(closedOfFirst.get() == FIRST) { "closed ${closedOfFirst.get()} of $FIRST" }
        if (renewed.get() == 1) check(content.holdsPieces()) { "the next answer's byte is not there" }
    }

    private companion object {
        const val FIRST = 2
        const val NEXT = 9
    }
}

/** The read has the turn, and waited. */
internal class WaitedReadModel : ContentUsedAgainModel({ check(it.isNotNow(it.takeNow(1))) }, { it.landed(NotNow, 1) })

class ContentUsedAgainLincheckTest {
    @Test
    fun aReadThatWaitedAndTheNextCallNeverShareAByte() = modelled(WaitedReadModel::class.java)

    private fun modelled(model: Class<out ContentUsedAgainModel>) =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(5_000)
            // The process's table of segments is not under test, and picks its slots by thread.
            .addGuarantee(forClasses { it.startsWith("com.ditchoom.buffer.") }.allMethods().ignore())
            .addCustomScenario {
                parallel {
                    thread { actor(ContentUsedAgainModel::readGoesOn) }
                    thread { actor(ContentUsedAgainModel::nextCall) }
                }
            }.check(model)
}
