package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.chunk.GatherStart
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [EarlySendSink] model checked: writers (some small, early; some past the byte bound, late) race the platform's
 * completions, which arrive in order from one thread, one of them failing, and a close that waits for the sends in flight.
 * The bounds are 2 early sends and 8 bytes so a few writes reach the late gather. [Validate] checks, once everything ran
 * and every send was completed: no more sends in the platform than the early bound plus the one late gather; the platform's
 * send never ran on two threads at once; every send completed once; every write ended exactly once; a write made after a
 * recorded failure failed and started no send; the close's wait ended.
 *
 * [CountBoundIgnored] is the control: a sink that admits every small gather as early, so the count bound is not kept. It
 * MUST fail; if it passes, this check no longer reaches the bound.
 */
@Param(name = "id", gen = IntGen::class, conf = "0:2")
abstract class EarlySendModel {
    private val sends = ConcurrentLinkedQueue<Long>()
    private val sendCount = AtomicInteger()
    private val completedCount = AtomicInteger()
    private val inSend = AtomicInteger()
    private val overlaps = AtomicInteger()
    private val maxOutstanding = AtomicInteger()
    private val ended = Array(IDS + 1) { AtomicInteger() }
    private val failedWrites = Array(IDS + 1) { AtomicInteger() }
    private val submitted = Array(IDS + 1) { AtomicInteger() }
    private val failures = AtomicInteger()

    @Volatile
    private var closeWait: CompletableDeferred<Unit>? = null

    @Volatile
    private var closeAsked = false

    @Volatile
    private var afterFailureSent = -1

    protected abstract fun admitsEverySmallGather(): Boolean

    private val platform =
        object : CopyingSend {
            override fun send(
                first: PendingWrite,
                count: Int,
                total: Long,
            ): Boolean {
                if (inSend.incrementAndGet() != 1) overlaps.incrementAndGet()
                sendCount.incrementAndGet()
                maxOutstanding.accumulateAndGet(sink.sendsOutstanding) { a, b -> maxOf(a, b) }
                sends.add(total)
                inSend.decrementAndGet()
                return true
            }
        }

    private val sink: EarlySendSink =
        object : EarlySendSink(platform, maxEarlySends = 2, maxEarlyBytes = 8) {
            override fun isEarly(total: Long): Boolean = if (admitsEverySmallGather()) total <= 8 else super.isEarly(total)
        }
    private val writer = PackingWriter(sink) { _, _ -> error("no suspended callers") }.also { sink.writer = it }

    private inner class Write(
        val id: Int,
        size: Int,
    ) : PendingWrite() {
        override val buffer: ReadBuffer =
            BufferFactory.managed().allocate(size.bytes).also {
                repeat(size) { _ -> it.writeByte(id.toByte()) }
                it.resetForRead()
            }

        override fun written() {
            ended[id].incrementAndGet()
        }

        override fun failed(cause: Throwable) {
            ended[id].incrementAndGet()
            failedWrites[id].incrementAndGet()
        }
    }

    private fun write(
        id: Int,
        size: Int,
    ) {
        val w = Write(id, size)
        w.arm()
        submitted[id].incrementAndGet()
        writer.enter(w, GatherStart.Now)
    }

    @Operation
    fun small(
        @Param(name = "id") id: Int,
    ) = write(id, 1)

    @Operation
    fun big(
        @Param(name = "id") id: Int,
    ) = write(id, 9)

    /** The platform answers the oldest send, well. */
    @Operation(nonParallelGroup = NW)
    fun completeOk() {
        if (sends.poll() == null) return
        completedCount.incrementAndGet()
        sink.completed(null)
    }

    /** The platform answers the oldest send with a failure. */
    @Operation(nonParallelGroup = NW)
    fun completeFailed() {
        if (sends.poll() == null) return
        completedCount.incrementAndGet()
        failures.incrementAndGet()
        sink.completed(TransportException(ClosedFault.Closed))
    }

    /** The platform says the link failed, and answers no send for it. */
    @Operation(nonParallelGroup = LINK)
    fun linkFails() {
        linkFailed = true
        sink.linkFailed(TransportException(ClosedFault.Closed))
    }

    @Volatile
    private var linkFailed = false

    @Volatile
    private var strandedByTheLink = false

    /** A close asks to wait for the sends in flight; once. */
    @Operation(nonParallelGroup = CLOSE)
    fun close() {
        if (closeAsked) return
        closeAsked = true
        closeWait = sink.whenSent()
    }

    /** After everything: the platform answers every send still in flight, and the last write is made. */
    @Operation(nonParallelGroup = NW)
    fun finish() {
        // Before any answer that is still owed: a failed link owes none, so every write is over by now.
        if (linkFailed) strandedByTheLink = (0..IDS).any { ended[it].get() != submitted[it].get() }
        while (true) {
            sends.poll() ?: break
            completedCount.incrementAndGet()
            sink.completed(null)
        }
        // A write made now: after a recorded failure it must fail and start no send.
        val before = sendCount.get()
        write(IDS, 1)
        if (sink.failure() != null || linkFailed) afterFailureSent = sendCount.get() - before
        while (true) {
            sends.poll() ?: break
            completedCount.incrementAndGet()
            sink.completed(null)
        }
        finished = true
    }

    @Volatile
    private var finished = false

    @Validate
    fun boundsAndExactlyOnce() {
        check(overlaps.get() == 0) { "the platform's send ran on two threads at once" }
        check(
            maxOutstanding.get() <= 3,
        ) { "${maxOutstanding.get()} sends in the platform: past the early bound (2) plus the one late gather" }
        if (!finished) return
        check(!strandedByTheLink) { "a write still waited for a send's answer after the link had failed" }
        check(completedCount.get() == sendCount.get()) { "sent ${sendCount.get()}, completed ${completedCount.get()}" }
        check(sink.sendsOutstanding == 0) { "${sink.sendsOutstanding} sends still counted after all completed" }
        for (id in 0..IDS) {
            check(ended[id].get() == submitted[id].get()) {
                "write $id: submitted ${submitted[id].get()}, ended ${ended[id].get()} (stranded or doubled)"
            }
        }
        if (sink.failure() != null || linkFailed) {
            check(failedWrites[IDS].get() == 1 && afterFailureSent == 0) {
                "a write after a recorded failure must fail and start no send (failed ${failedWrites[IDS].get()}, sent $afterFailureSent)"
            }
        }
        closeWait?.let { check(it.isCompleted) { "the close's wait never ended with nothing in flight" } }
    }

    companion object {
        const val IDS = 3
        const val NW = "nw"
        const val CLOSE = "close"
        const val LINK = "link"
    }
}

class HonestEarlySend : EarlySendModel() {
    override fun admitsEverySmallGather() = false
}

class CountBoundIgnored : EarlySendModel() {
    override fun admitsEverySmallGather() = true
}

private fun earlyOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(EarlySendModel::small, 0)
                    actor(EarlySendModel::small, 1)
                    actor(EarlySendModel::big, 2)
                }
                thread {
                    actor(EarlySendModel::small, 2)
                    actor(EarlySendModel::small, 0)
                    actor(EarlySendModel::small, 1)
                }
                thread {
                    actor(EarlySendModel::completeOk)
                    actor(EarlySendModel::completeFailed)
                    actor(EarlySendModel::completeOk)
                }
                thread { actor(EarlySendModel::close) }
            }
            post { actor(EarlySendModel::finish) }
        }.addCustomScenario {
            parallel {
                thread {
                    actor(EarlySendModel::small, 0)
                    actor(EarlySendModel::small, 1)
                    actor(EarlySendModel::small, 2)
                    actor(EarlySendModel::small, 2)
                }
                thread {
                    actor(EarlySendModel::completeOk)
                    actor(EarlySendModel::completeOk)
                    actor(EarlySendModel::completeOk)
                }
                thread {
                    actor(EarlySendModel::close)
                }
            }
            post { actor(EarlySendModel::finish) }
        }.addCustomScenario {
            // Two late gathers, one after the other, and a link that fails around either.
            parallel {
                thread {
                    actor(EarlySendModel::big, 0)
                    actor(EarlySendModel::big, 1)
                }
                thread { actor(EarlySendModel::completeOk) }
                thread { actor(EarlySendModel::linkFails) }
            }
            post { actor(EarlySendModel::finish) }
        }

class EarlySendSinkLincheckTest {
    @Test
    fun theBoundsHoldEverySendAndWriteEndsOnceAndAFailureEndsTheWriter() {
        earlyOptions().check(HonestEarlySend::class.java)
    }

    @Test
    fun aCountBoundThatIsNotKeptLetsMoreSendsIntoThePlatform() {
        val failure = assertFailsWith<LincheckAssertionError> { earlyOptions().check(CountBoundIgnored::class.java) }
        assertContains(failure.message.orEmpty(), "past the early bound")
    }
}
