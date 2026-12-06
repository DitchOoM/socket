package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.PlatformBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/** What the model drives: a seat reader's caller side, loop side and close. */
internal interface ModelledReader {
    suspend fun read(): PlatformBuffer

    fun readable(): Boolean

    fun fail(cause: Throwable)
}

/**
 * [SeatReader] model checked as [TcpSeat] drives it. The caller's reads run as coroutines on a dispatcher the caller
 * thread steps ([runReader]), so a wake and a deadline ([cancelRead]) can both land before the reader runs, as they do
 * on a real dispatcher; the loop runs the queued arm task or, with read interest on, reads the channel for the reader;
 * the peer sends chunks; a close fails the reader from a fourth thread. Every actor returns at once (a read that waits
 * stays in flight), so [Validate] is the whole check: the chunks reads got are the script's prefix, in order; no chunk
 * the channel handed out was freed by the seat unless the socket closed, and then only the one read ahead; nothing
 * failed but the close; the arm task was never queued twice; and no read waits with read interest off, no arm queued
 * and nothing left to run (stranded).
 *
 * Two controls MUST fail, or this check no longer reaches what they broke: [ClaimsWhatItSaw] (the wait before
 * `a90508af2`) and [HandsBytesAcrossTheResume] (the loop's hand-off before the M2 fix).
 */
abstract class SeatReaderModel {
    private val channel = ScriptedChannel()
    private val chunks = CountingChunks()
    private val queued = AtomicInteger()
    private val doubleQueued = AtomicInteger()
    private val got = ConcurrentLinkedQueue<Int>()
    private val failures = ConcurrentLinkedQueue<String>()
    private val reading = AtomicInteger()
    private val steps = SteppedDispatcher()

    /** Caller thread only: the read in flight. */
    private var inFlight: Job = Job().also { it.complete() }

    /** Loop thread only: whether read interest is on. */
    private var interest = false

    @Volatile
    private var closed = false

    private val arms =
        ReadInterest {
            if (queued.incrementAndGet() != 1) doubleQueued.incrementAndGet()
        }

    internal abstract fun reader(
        channel: ChannelRead,
        chunks: ChunkSource,
        arms: ReadInterest,
    ): ModelledReader

    private val reader: ModelledReader by lazy { reader(channel, chunks, arms) }

    private suspend fun readOnce() {
        reading.incrementAndGet()
        try {
            val bytes = reader.read()
            got += bytes[0].toInt() - 1
        } catch (e: CancellationException) {
            throw e
        } catch (e: Closed) {
            Unit
        } catch (e: Throwable) {
            failures += e.toString()
        } finally {
            reading.decrementAndGet()
        }
    }

    /** A read starts on the caller's thread and runs until it waits (one at a time: the socket's read mutex). */
    @Operation(nonParallelGroup = CALLER)
    fun startRead() {
        if (inFlight.isActive) return
        inFlight = CoroutineScope(steps).launch(start = CoroutineStart.UNDISPATCHED) { readOnce() }
    }

    /** The read's deadline fires: its job is cancelled, and it learns so when its dispatcher runs it. */
    @Operation(nonParallelGroup = CALLER)
    fun cancelRead() = inFlight.cancel()

    /** The reader's dispatcher runs what was handed to it: a wake, a cancellation. */
    @Operation(nonParallelGroup = CALLER)
    fun runReader() = steps.runAll()

    @Operation(nonParallelGroup = LOOP)
    fun loopTurn() {
        if (queued.get() > 0) {
            queued.decrementAndGet()
            interest = true
        } else if (interest && !reader.readable()) {
            interest = false
        }
    }

    @Operation(nonParallelGroup = PEER)
    fun send() = channel.send()

    @Operation(nonParallelGroup = CLOSER)
    fun close() {
        closed = true
        reader.fail(Closed())
    }

    @Validate
    fun chunksArriveOnceInOrderAndNoneIsLost() {
        check(failures.isEmpty()) { "a read failed with something other than the close: $failures" }
        check(doubleQueued.get() == 0) { "the arm task was queued while already queued" }
        val ids = got.toList()
        check(ids == ids.indices.toList()) { "reads got $ids: a chunk was skipped, repeated or reordered" }
        val freed = chunks.freedWithBytes()
        check(freed.all { it >= ids.size }) { "the seat freed chunk(s) $freed that no read got, and later chunks were read: lost" }
        check(closed || freed.isEmpty()) { "the seat freed chunk(s) $freed with nobody closing: lost" }
        check(freed.size <= 1) { "the seat freed more than the one chunk read ahead: $freed" }
        steps.runAll()
        check(closed || reading.get() == 0 || interest || queued.get() > 0) {
            "a read waits with read interest off, no arm queued and nothing to run: stranded"
        }
    }
}

internal class Closed : RuntimeException()

private const val CALLER = "caller"
private const val LOOP = "loop"
private const val PEER = "peer"
private const val CLOSER = "closer"

private class Current(
    private val seat: SeatReader,
) : ModelledReader {
    override suspend fun read() = seat.read { EndOfStream() }

    override fun readable() = seat.readable()

    override fun fail(cause: Throwable) = seat.fail(cause)
}

private class Old(
    private val seat: OldSeatReader,
) : ModelledReader {
    override suspend fun read() = seat.read()

    override fun readable() = seat.readable()

    override fun fail(cause: Throwable) = seat.fail(cause)
}

class SeatReaderHonestModel : SeatReaderModel() {
    override fun reader(
        channel: ChannelRead,
        chunks: ChunkSource,
        arms: ReadInterest,
    ): ModelledReader = Current(SeatReader(channel, chunks, arms))
}

class ClaimsWhatItSaw : SeatReaderModel() {
    override fun reader(
        channel: ChannelRead,
        chunks: ChunkSource,
        arms: ReadInterest,
    ): ModelledReader = Old(OldSeatReader(channel, chunks, arms, OldReading.ClaimsWhatItSaw))
}

class HandsBytesAcrossTheResume : SeatReaderModel() {
    override fun reader(
        channel: ChannelRead,
        chunks: ChunkSource,
        arms: ReadInterest,
    ): ModelledReader = Old(OldSeatReader(channel, chunks, arms, OldReading.HandsBytesAcrossTheResume))
}

private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            // A read gives up, the loop reads for it, and the next read looks while the loop delivers (a90508af2).
            parallel {
                thread {
                    actor(SeatReaderModel::startRead)
                    actor(SeatReaderModel::cancelRead)
                    actor(SeatReaderModel::runReader)
                    actor(SeatReaderModel::startRead)
                    actor(SeatReaderModel::runReader)
                }
                thread {
                    actor(SeatReaderModel::loopTurn)
                    actor(SeatReaderModel::loopTurn)
                    actor(SeatReaderModel::loopTurn)
                }
                thread { actor(SeatReaderModel::send) }
            }
        }.addCustomScenario {
            // The loop wakes a read and its deadline fires before its dispatcher runs it (M2).
            parallel {
                thread {
                    actor(SeatReaderModel::startRead)
                    actor(SeatReaderModel::cancelRead)
                    actor(SeatReaderModel::runReader)
                    actor(SeatReaderModel::startRead)
                    actor(SeatReaderModel::runReader)
                }
                thread {
                    actor(SeatReaderModel::loopTurn)
                    actor(SeatReaderModel::loopTurn)
                }
                thread {
                    actor(SeatReaderModel::send)
                    actor(SeatReaderModel::send)
                }
            }
        }.addCustomScenario {
            parallel {
                thread {
                    actor(SeatReaderModel::startRead)
                    actor(SeatReaderModel::runReader)
                    actor(SeatReaderModel::startRead)
                    actor(SeatReaderModel::runReader)
                }
                thread {
                    actor(SeatReaderModel::loopTurn)
                    actor(SeatReaderModel::loopTurn)
                }
                thread { actor(SeatReaderModel::send) }
                thread { actor(SeatReaderModel::close) }
            }
        }

class SeatReaderLincheckTest {
    @Test
    fun readsCancelsDeliveriesAndACloseLoseDoubleAndStrandNothing() {
        options().check(SeatReaderHonestModel::class.java)
    }

    @Test
    fun aWaitThatClaimsTheStateItSawFailsWhenTheLoopDeliveredMeanwhile() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(ClaimsWhatItSaw::class.java) }
        assertContains(failure.message.orEmpty(), "IllegalStateException")
    }

    @Test
    fun bytesHandedAcrossACancellableResumeAreLostToALateDeadline() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(HandsBytesAcrossTheResume::class.java) }
        assertContains(failure.message.orEmpty(), "lost")
    }
}
