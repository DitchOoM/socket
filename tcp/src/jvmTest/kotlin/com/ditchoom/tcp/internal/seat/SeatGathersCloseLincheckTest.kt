@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.transport.SocketOperation
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * [SeatGathers] model checked against the ways a seat's writes end early: a caller gives up on its write (skipped while
 * queued; the link closes once its bytes are in a gather), and the socket closes from another thread. The loop runs
 * the seat's tasks in turn; the selector reports the socket writable only while it is open (a closed channel's key is
 * never reported again). [Validate] checks, once the loop has run everything owed: every write ended exactly once
 * (written, failed or skipped), none is left waiting, every cancelled caller that waits for its gather was told it is over, and the gather task was never queued twice.
 *
 * [ClosesOnlyTheChannel] is the control: a cancelled write that closes the channel and not the seat (before S1). It
 * MUST fail (a parked write stranded); if it passes, this check no longer reaches a close under a parked gather.
 */
@Param(name = "id", gen = IntGen::class, conf = "0:3")
abstract class SeatGathersCloseModel {
    private val submitted = AtomicIntegerArray(IDS)
    private val written = AtomicIntegerArray(IDS)
    private val failed = AtomicIntegerArray(IDS)
    private val skipped = AtomicIntegerArray(IDS)
    private val latest = AtomicReferenceArray<Write>(IDS)
    private val jobs = ConcurrentLinkedQueue<Job>()

    /** What each cancelled caller whose bytes were in a gather waits on, as the seat's [CancelledCaller.WaitsForTheGather] has it. */
    private val waits = ConcurrentLinkedQueue<CompletableDeferred<Unit>>()
    private val gatherQueued = AtomicInteger()
    private val doubleQueued = AtomicInteger()
    private val calls = AtomicInteger()
    private val onLoop = ThreadLocal.withInitial { false }

    @Volatile
    private var closed = false

    @Volatile
    private var finished = false

    /** Loop thread only: the Detach task ran. */
    private var detached = false

    private class Job(
        val selectorReported: Boolean,
        val run: Runnable,
    )

    /** Takes everything on even calls and one byte on odd ones; fails once closed. */
    private val socket =
        Writev { sources, count ->
            if (closed) {
                throw com.ditchoom.tcp
                    .wrapJvmException(
                        IOException("closed"),
                        com.ditchoom.tcp.WhileDialing
                            .Not(SocketOperation.Read),
                    )
            }
            var left = if (calls.getAndIncrement() % 2 == 0) Long.MAX_VALUE else 1L
            var taken = 0L
            for (i in 0 until count) {
                val b = sources[i]!!.nioBytes()
                while (b.hasRemaining() && left > 0) {
                    b.get()
                    left--
                    taken++
                }
            }
            taken
        }

    protected abstract fun closesTheSeat(): Boolean

    private val gathers: SeatGathers =
        SeatGathers(
            socket,
            object : WriteInterest {
                override val onLoop: Boolean get() = this@SeatGathersCloseModel.onLoop.get()

                // As TcpSeat's ArmWrite task: a seat already detached abandons the gather, else write interest goes on
                // and the selector reports the socket writable (while it is open).
                override fun armWrite() {
                    if (gatherQueued.incrementAndGet() != 1) doubleQueued.incrementAndGet()
                    jobs.add(
                        Job(selectorReported = false) {
                            if (detached) {
                                gatherQueued.decrementAndGet()
                                gathers.abandon(IOException("socket closed"))
                            } else {
                                jobs.add(
                                    Job(selectorReported = true) {
                                        gatherQueued.decrementAndGet()
                                        gathers.resume()
                                    },
                                )
                            }
                        },
                    )
                }

                override fun handOff() = oweGather()

                override fun closeLink() = closeSocket()
            },
            callerGathers = 1,
            coalescing = WriteCoalescing.Turn,
        )

    private val writer = PackingWriter(gathers) { _, _ -> error("no suspended callers") }.also { gathers.writer = it }

    private fun oweGather() {
        if (gatherQueued.incrementAndGet() != 1) doubleQueued.incrementAndGet()
        jobs.add(
            Job(selectorReported = false) {
                gatherQueued.decrementAndGet()
                gathers.resume()
            },
        )
    }

    /** As [TcpSeat.close] then the channel: queued writes fail, the Detach task abandons a parked gather. */
    private fun closeSocket() {
        if (closesTheSeat()) {
            val cause = IOException("socket closed")
            writer.close(cause)
            jobs.add(
                Job(selectorReported = false) {
                    detached = true
                    gathers.abandon(cause)
                },
            )
        }
        closed = true
    }

    private inner class Write(
        val id: Int,
    ) : PendingWrite() {
        override val buffer =
            BufferFactory.managed().allocate(2.bytes).also {
                it.writeByte(id.toByte())
                it.writeByte(id.toByte())
                it.resetForRead()
            }

        override fun written() {
            written.incrementAndGet(id)
        }

        override fun failed(cause: Throwable) {
            failed.incrementAndGet(id)
        }
    }

    @Operation
    fun write(
        @Param(name = "id") id: Int,
    ) {
        val w = Write(id)
        w.arm()
        latest.set(id, w)
        submitted.incrementAndGet(id)
        writer.submit(w)
    }

    /** The caller of write [id] gives up, as [PackingWriter]'s cancel does. */
    @Operation
    fun cancel(
        @Param(name = "id") id: Int,
    ) {
        val w = latest.get(id) ?: return
        if (w.cancel()) {
            skipped.incrementAndGet(id)
        } else if (w.isTaken) {
            waits += w.watchOver()
            gathers.takenCancelled()
        }
    }

    @Operation(nonParallelGroup = CLOSER)
    fun close() = closeSocket()

    @Operation(nonParallelGroup = LOOP)
    fun loopTurn() {
        val job = jobs.poll() ?: return
        // A closed channel's key is never reported again: its writability job is dropped, as the selector drops it.
        if (job.selectorReported && closed) {
            gatherQueued.decrementAndGet()
            return
        }
        onLoop.set(true)
        try {
            job.run.run()
        } finally {
            onLoop.set(false)
        }
    }

    @Operation(nonParallelGroup = LOOP)
    fun finish() {
        repeat(IDS * 4) { loopTurn() }
        finished = true
    }

    @Validate
    fun everyWriteEndsOnce() {
        check(doubleQueued.get() == 0) { "a seat task was queued while already queued" }
        if (!finished) return
        check(waits.all { it.isCompleted }) { "a cancelled caller was left waiting for its gather (stranded)" }
        for (id in 0 until IDS) {
            val asked = submitted.get(id)
            val ended = written.get(id) + failed.get(id) + skipped.get(id)
            check(ended == asked) {
                "write $id: submitted $asked, written ${written.get(id)}, failed ${failed.get(id)}, skipped " +
                    "${skipped.get(id)} (stranded or ended twice)"
            }
        }
    }

    companion object {
        const val IDS = 4
    }
}

private const val LOOP = "loop"
private const val CLOSER = "closer"

class SeatGathersCloseHonestModel : SeatGathersCloseModel() {
    override fun closesTheSeat() = true
}

class ClosesOnlyTheChannel : SeatGathersCloseModel() {
    override fun closesTheSeat() = false
}

private fun closeOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            // A write parks on a full send buffer, its caller gives up (the link closes), a later write queues.
            parallel {
                thread {
                    actor(SeatGathersCloseModel::write, 0)
                    actor(SeatGathersCloseModel::cancel, 0)
                }
                thread { actor(SeatGathersCloseModel::write, 1) }
                thread {
                    actor(SeatGathersCloseModel::loopTurn)
                    actor(SeatGathersCloseModel::loopTurn)
                }
            }
            post { actor(SeatGathersCloseModel::finish) }
        }.addCustomScenario {
            parallel {
                thread {
                    actor(SeatGathersCloseModel::write, 0)
                    actor(SeatGathersCloseModel::write, 2)
                }
                thread {
                    actor(SeatGathersCloseModel::write, 1)
                    actor(SeatGathersCloseModel::cancel, 1)
                }
                thread {
                    actor(SeatGathersCloseModel::loopTurn)
                    actor(SeatGathersCloseModel::loopTurn)
                }
                thread { actor(SeatGathersCloseModel::close) }
            }
            post { actor(SeatGathersCloseModel::finish) }
        }

class SeatGathersCloseLincheckTest {
    @Test
    fun cancelledWritesAndACloseEndEveryWriteOnce() {
        closeOptions().check(SeatGathersCloseHonestModel::class.java)
    }

    @Test
    fun aCancelThatClosesOnlyTheChannelStrandsAParkedWrite() {
        val failure = assertFailsWith<LincheckAssertionError> { closeOptions().check(ClosesOnlyTheChannel::class.java) }
        assertContains(failure.message.orEmpty(), "stranded")
    }
}
