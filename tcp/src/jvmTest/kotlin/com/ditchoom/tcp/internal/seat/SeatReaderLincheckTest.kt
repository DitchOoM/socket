package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.transport.LocalStall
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
import kotlin.time.Duration.Companion.seconds

/** What the model drives: a seat reader's caller side, loop side and close. */
internal interface ModelledReader {
    suspend fun read(): PlatformBuffer

    /** The reader leaves the bytes its last read returned for its next. */
    fun unread(buffer: PlatformBuffer)

    fun readable(): Boolean

    fun fail(cause: Throwable)

    /** The loop's deadline fired, naming the wait it was armed for. */
    fun expire(due: Long)
}

/** The model's read deadline: records the dues armed (the loop's fires name them, possibly long after) and what disarmed. */
internal class RecordedDeadlines : ReadDeadlines {
    private val next = AtomicInteger()
    val armed = ConcurrentLinkedQueue<Long>()

    @Volatile
    var latest = 0L

    override fun dueIn(timeout: kotlin.time.Duration): Long = next.incrementAndGet().toLong()

    override fun arm(due: Long) {
        latest = due
        armed += due
    }

    override fun disarm() = Unit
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
 * Four controls MUST fail, or this check no longer reaches what they broke: [ClaimsWhatItSaw] (the wait before
 * `a90508af2`), [HandsBytesAcrossTheResume] (the loop's hand-off before the M2 fix), [TrustsAStaleArmedFlag] (read
 * interest kept across deliveries, with the wait deciding from a look taken before it is published) and
 * [CopiesAheadBetweenSlots] (bytes left unread with a buffer in each `Ahead`).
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
        deadlines: RecordedDeadlines,
    ): ModelledReader

    private val deadlines = RecordedDeadlines()
    private val fired = ConcurrentLinkedQueue<Long>()
    private val expired = ConcurrentLinkedQueue<Long>()

    private val reader: ModelledReader by lazy { reader(channel, chunks, arms, deadlines) }

    private suspend fun readOnce(then: (PlatformBuffer) -> Unit) {
        reading.incrementAndGet()
        try {
            then(reader.read())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Closed) {
            Unit
        } catch (e: ReadDeadlineExpired) {
            expired += e.due
        } catch (e: Throwable) {
            failures += e.toString()
        } finally {
            reading.decrementAndGet()
        }
    }

    /** A read starts on the caller's thread and runs until it waits (one at a time: the socket's read mutex). */
    @Operation(nonParallelGroup = CALLER)
    fun startRead() = start { got += it[0].toInt() - 1 }

    /** A read that leaves what it got for the next one, as TLS's raw read leaves what did not fit. */
    @Operation(nonParallelGroup = CALLER)
    fun startReadLeftUnread() = start { reader.unread(it) }

    private fun start(then: (PlatformBuffer) -> Unit) {
        if (inFlight.isActive) return
        inFlight = CoroutineScope(steps).launch(start = CoroutineStart.UNDISPATCHED) { readOnce(then) }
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

    /** The deadline of the first wait ever armed fires, however late: usually a wait that is long over. */
    @Operation(nonParallelGroup = LOOP)
    fun firstDeadlineFires() {
        val due = deadlines.armed.firstOrNull() ?: return
        fired += due
        reader.expire(due)
    }

    /** The deadline of the latest wait armed fires. */
    @Operation(nonParallelGroup = LOOP)
    fun latestDeadlineFires() {
        val due = deadlines.armed.lastOrNull() ?: return
        fired += due
        reader.expire(due)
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
        check(expired.all { it in fired }) { "a wait ended by a deadline that named another wait: expired $expired, fired $fired" }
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

private open class Current(
    private val seat: SeatReader,
) : ModelledReader {
    override suspend fun read() = seat.read(30.seconds) { EndOfStream() }

    override fun unread(buffer: PlatformBuffer) = seat.unread(buffer)

    override fun readable() = seat.readable()

    override fun fail(cause: Throwable) = seat.fail(cause)

    override fun expire(due: Long) = seat.expire(due, LocalStall.Observed.None)
}

/** As TLS's raw read takes bytes: those already ahead without suspending. */
private class TakesAhead(
    private val seat: SeatReader,
) : Current(seat) {
    override suspend fun read() = seat.takeAheadOr { super.read() }
}

/** Control: a deadline that ends whatever wait is current, not the wait it was armed for. */
private class ExpiresAnyWait(
    private val seat: SeatReader,
    private val deadlines: RecordedDeadlines,
) : ModelledReader {
    override suspend fun read() = seat.read(30.seconds) { EndOfStream() }

    override fun unread(buffer: PlatformBuffer) = seat.unread(buffer)

    override fun readable() = seat.readable()

    override fun fail(cause: Throwable) = seat.fail(cause)

    override fun expire(due: Long) = seat.expire(deadlines.latest, LocalStall.Observed.None)
}

private class Old(
    private val seat: OldSeatReader,
) : ModelledReader {
    override suspend fun read() = seat.read()

    override fun unread(buffer: PlatformBuffer) = error("no model of an old reader leaves bytes unread")

    override fun readable() = seat.readable()

    override fun fail(cause: Throwable) = seat.fail(cause)

    override fun expire(due: Long) = Unit
}

class SeatReaderHonestModel : SeatReaderModel() {
    override fun reader(
        channel: ChannelRead,
        chunks: ChunkSource,
        arms: ReadInterest,
        deadlines: RecordedDeadlines,
    ): ModelledReader = Current(SeatReader(channel, chunks, arms, deadlines = deadlines))
}

class ExpiresWhateverWaits : SeatReaderModel() {
    override fun reader(
        channel: ChannelRead,
        chunks: ChunkSource,
        arms: ReadInterest,
        deadlines: RecordedDeadlines,
    ): ModelledReader = ExpiresAnyWait(SeatReader(channel, chunks, arms, deadlines = deadlines), deadlines)
}

class ClaimsWhatItSaw : SeatReaderModel() {
    override fun reader(
        channel: ChannelRead,
        chunks: ChunkSource,
        arms: ReadInterest,
        deadlines: RecordedDeadlines,
    ): ModelledReader = Old(OldSeatReader(channel, chunks, arms, OldReading.ClaimsWhatItSaw))
}

class HandsBytesAcrossTheResume : SeatReaderModel() {
    override fun reader(
        channel: ChannelRead,
        chunks: ChunkSource,
        arms: ReadInterest,
        deadlines: RecordedDeadlines,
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
        }.addCustomScenario {
            // A wait's deadline fires after the wait is over and another is parked: the first read waited and was woken,
            // the second now waits, and the first wait's deadline (still queued on the loop) falls due.
            initial {
                actor(SeatReaderModel::startRead)
                actor(SeatReaderModel::runReader)
                actor(SeatReaderModel::loopTurn)
                actor(SeatReaderModel::send)
                actor(SeatReaderModel::loopTurn)
                actor(SeatReaderModel::runReader)
                actor(SeatReaderModel::startRead)
                actor(SeatReaderModel::runReader)
            }
            parallel {
                thread {
                    actor(SeatReaderModel::firstDeadlineFires)
                    actor(SeatReaderModel::runReader)
                }
                thread {
                    actor(SeatReaderModel::send)
                    actor(SeatReaderModel::loopTurn)
                }
            }
        }

class TrustsAStaleArmedFlag : SeatReaderModel() {
    override fun reader(
        channel: ChannelRead,
        chunks: ChunkSource,
        arms: ReadInterest,
        deadlines: RecordedDeadlines,
    ): ModelledReader = Old(OldSeatReader(channel, chunks, arms, OldReading.TrustsAnArmedFlag))
}

/**
 * Read interest kept across a delivery: the first read waited and the loop delivered to it, so interest is on. The
 * next read finds nothing inline and waits while the loop sees the channel readable with nobody owed the bytes and drops
 * interest: the wait must still end up with interest on or an arm queued.
 */
private fun ModelCheckingOptions.withTheKeptInterestRace(): ModelCheckingOptions =
    addCustomScenario {
        initial {
            actor(SeatReaderModel::startRead)
            actor(SeatReaderModel::loopTurn)
            actor(SeatReaderModel::send)
            actor(SeatReaderModel::loopTurn)
            actor(SeatReaderModel::runReader)
        }
        parallel {
            thread {
                actor(SeatReaderModel::startRead)
                actor(SeatReaderModel::runReader)
            }
            thread {
                actor(SeatReaderModel::loopTurn)
                actor(SeatReaderModel::loopTurn)
            }
            thread { actor(SeatReaderModel::send) }
        }
    }

class SeatReaderTakesAheadModel : SeatReaderModel() {
    override fun reader(
        channel: ChannelRead,
        chunks: ChunkSource,
        arms: ReadInterest,
        deadlines: RecordedDeadlines,
    ): ModelledReader = TakesAhead(SeatReader(channel, chunks, arms, deadlines = deadlines))
}

class CopiesAheadBetweenSlots : SeatReaderModel() {
    override fun reader(
        channel: ChannelRead,
        chunks: ChunkSource,
        arms: ReadInterest,
        deadlines: RecordedDeadlines,
    ): ModelledReader = CopiedAheadReader(channel, chunks, arms)
}

/**
 * Bytes left unread while read interest stays on: chunk 0 waits read ahead with interest on, and the loop, seeing the
 * channel readable, drops interest while the reader takes chunk 0, leaves chunk 1 unread in its place and reads on.
 */
private fun unreadRace(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(20_000)
        .addCustomScenario {
            initial {
                actor(SeatReaderModel::startReadLeftUnread)
                actor(SeatReaderModel::loopTurn)
                actor(SeatReaderModel::send)
                actor(SeatReaderModel::loopTurn)
                actor(SeatReaderModel::runReader)
                actor(SeatReaderModel::send)
            }
            parallel {
                thread {
                    actor(SeatReaderModel::startRead)
                    actor(SeatReaderModel::startReadLeftUnread)
                    actor(SeatReaderModel::startRead)
                }
                thread { actor(SeatReaderModel::loopTurn) }
            }
        }

class SeatReaderLincheckTest {
    @Test
    fun bytesLeftUnreadWhileTheLoopDropsInterestAreReadOnceInOrder() {
        unreadRace().check(SeatReaderHonestModel::class.java)
        unreadRace().check(SeatReaderTakesAheadModel::class.java)
    }

    /** As above with a close too: the bytes left unread go back at most once, and never ones a read got. */
    @Test
    fun bytesLeftUnreadWhileTheLoopDropsInterestAndASocketClosesGoBackOnce() {
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(20_000)
            .addCustomScenario {
                initial {
                    actor(SeatReaderModel::startReadLeftUnread)
                    actor(SeatReaderModel::loopTurn)
                    actor(SeatReaderModel::send)
                    actor(SeatReaderModel::loopTurn)
                    actor(SeatReaderModel::runReader)
                    actor(SeatReaderModel::send)
                }
                parallel {
                    thread {
                        actor(SeatReaderModel::startRead)
                        actor(SeatReaderModel::startReadLeftUnread)
                    }
                    thread { actor(SeatReaderModel::loopTurn) }
                    thread { actor(SeatReaderModel::close) }
                }
            }.check(SeatReaderTakesAheadModel::class.java)
    }

    @Test
    fun droppingInterestByCopyingTheBytesAheadPublishesTakenBytesAndLosesTheUnread() {
        val failure = assertFailsWith<LincheckAssertionError> { unreadRace().check(CopiesAheadBetweenSlots::class.java) }
        assertContains(failure.message.orEmpty(), "a chunk was skipped, repeated or reordered")
    }

    @Test
    fun readsCancelsDeliveriesAndACloseLoseDoubleAndStrandNothing() {
        options().withTheKeptInterestRace().check(SeatReaderHonestModel::class.java)
    }

    @Test
    fun aWaitThatTrustsAnArmedFlagReadBeforeItWasPublishedStrands() {
        val failure =
            assertFailsWith<LincheckAssertionError> {
                ModelCheckingOptions()
                    .iterations(0)
                    .invocationsPerIteration(5000)
                    .withTheKeptInterestRace()
                    .check(TrustsAStaleArmedFlag::class.java)
            }
        assertContains(failure.message.orEmpty(), "stranded")
    }

    @Test
    fun aDeadlineThatEndsAnotherWaitThanTheOneItNamedFails() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(ExpiresWhateverWaits::class.java) }
        assertContains(failure.message.orEmpty(), "named another wait")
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
