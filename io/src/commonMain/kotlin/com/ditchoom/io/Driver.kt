@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, com.ditchoom.sansio.InternalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.chunk.FactoryChunkMemory
import com.ditchoom.io.chunk.KeptMemory
import com.ditchoom.io.chunk.ReceiveChunkPool
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume

/**
 * Pumps [session] over [link] until the link ends, and answers how. The link is closed when this returns, and on
 * cancellation, which is rethrown. Bounds come from [limits] (what is held also from the session's windows, [KeptMemory]) and [chunkBytes] (one read's room), and all
 * of its memory from [memory], the transport's own.
 *
 * Three coroutines: the lane runs every turn of the machine and never waits on I/O; one reads, one writes, each
 * handed its next job by the lane through a [LaneSignal], and each reporting back the same way. A slow peer therefore
 * never stops the machine from reading its replies, and nothing waits for a lock.
 */
@InternalIoApi
suspend fun drive(
    link: ByteLink,
    session: Driven,
    clock: Clock,
    limits: Limits,
    chunkBytes: ByteCount,
    memory: BufferFactory,
): End {
    val chunk = chunkBytes.toIntOrThrow()
    val bounds =
        DriveBounds(
            chunkBytes = chunk,
            chunks =
                (
                    KeptMemory.boundFor(
                        limits,
                        session.unread,
                        chunk.toLong(),
                    ) / chunk
                ).coerceIn(2L, ReceiveChunkPool.MAX_CAPACITY.toLong()).toInt(),
            maxMessageBytes = minOf(limits.maxMessageBytes.inWholeBytes, Int.MAX_VALUE.toLong()),
            stagingBytes = STAGING_BYTES,
            maxQueuedSendBytes = limits.maxQueuedSendBytes.inWholeBytes,
        )
    try {
        session.awaitOpen()
    } catch (e: Throwable) {
        uncancelled { link.close() }
        throw e
    }
    return Driver(link, session, clock, bounds, memory).run()
}

/** The end of a link is carried out whatever becomes of its session. */
private suspend fun uncancelled(end: suspend () -> Unit) = withContext(NonCancellable) { end() }

/** One staging buffer: small output of one flush; a larger body is linked by reference instead. */
private const val STAGING_BYTES = 16 * 1024

@OptIn(ExperimentalAtomicApi::class)
private class Driver(
    private val link: ByteLink,
    private val session: Driven,
    private val clock: Clock,
    private val bounds: DriveBounds,
    private val factory: BufferFactory,
) : LentRuns {
    private val signal = LaneSignal()
    private val laneWait = SignalWait(signal)
    private val readGo = LaneSignal()
    private val writeGo = LaneSignal()
    private val memory = FactoryChunkMemory(factory)
    private val starved = StarveLatch(signal)
    private val pool = ReceiveChunkPool(bounds.chunkBytes, bounds.chunks, memory) { starved.recycled() }

    private val portions = Portions(factory)
    private val lane = DriverLane(session, link, pool, memory, bounds, this)

    /** The time the running timer posts [DriverLane.TIMER] at, or [DriverLane.NEVER]. */
    private var armedAt = DriverLane.NEVER

    /**
     * What the reader or the writer threw, first: their scope then cancels the lane, which sees only a cancellation. Set
     * before the throw leaves the child, so the lane's cancellation (which that throw causes) comes after it.
     */
    private val childThrew = AtomicReference<Throwable?>(null)

    override fun wake() = signal.post(DriverLane.WAKE)

    override fun letGo(lent: ReadBuffer) = ask(LetGoAsk.Wanted(lent))

    /** What [DriverLane.LET_GO] is about: what is wanted back, and what the write in flight let go of. */
    private fun ask(ask: LetGoAsk) {
        portions.portion.turns.ask(ask)
        signal.post(DriverLane.LET_GO)
    }

    suspend fun run(): End =
        coroutineScope {
            val reader = launch(start = CoroutineStart.UNDISPATCHED) { readLoop() }
            val writer = launch(start = CoroutineStart.UNDISPATCHED) { writeLoop() }
            // Not a child: a clock whose sleep ignores cancellation (a virtual one) must not hold the link's end.
            val timers = CoroutineScope(coroutineContext + Job())
            // How the machine is ended if the lane stops while the link is open: a bug thrown on the lane is End.Threw.
            var stopped: End = End.WeFinished
            try {
                session.opened(link.info, this@Driver, clock.now())
                lane.start(clock.now())
                while (true) {
                    if (lane.phase != LanePhase.Open) break
                    if (grantRead() == DriverLane.Grant.Go) readGo.post(GO)
                    if (lane.grantWrite() == DriverLane.Grant.Go) writeGo.post(GO)
                    if (lane.phase != LanePhase.Open) break
                    arm(timers)
                    val bits = laneWait.await()
                    if (bits and DriverLane.TIMER != 0) armedAt = DriverLane.NEVER
                    lane.turn(bits, clock.now())
                    if (bits and DriverLane.LET_GO != 0) letGo(this)
                }
                lane.end
            } catch (e: Throwable) {
                // A bug thrown on the lane, or by the reader or writer (the lane sees that as its scope's cancellation).
                val threw = if (e is CancellationException) childThrew.load() else e
                if (threw != null) stopped = End.Threw(threw)
                throw e
            } finally {
                timers.coroutineContext[Job]!!.cancel()
                uncancelled {
                    if (lane.phase == LanePhase.Open) lane.linkEnded(stopped, clock.now())
                    try {
                        // Throws for a code the link cannot carry: the machine's mistake, which must not keep the link or its memory.
                        if (lane.phase == LanePhase.Aborted) link.abort(lane.abortCode)
                    } finally {
                        link.close()
                        reader.cancelAndJoin()
                        writer.cancelAndJoin()
                        // The link is closed and nothing writes to it, so nothing reads what was asked for: the release below lets go of it.
                        lettingGo.forEach { it.cancelAndJoin() }
                        portions.clear()
                        lane.release()
                        pool.close()
                    }
                }
            }
        }

    /** Who asks the link for memory of the write in flight. None, as long as nobody gives up on a write. */
    private var lettingGo: List<Job> = emptyList()

    /** What others asked for: the lane lets go of what waits with it, and the write in flight of its part, on a coroutine of its own. */
    private fun letGo(scope: CoroutineScope) =
        portions.portion.turns.eachAsk { ask ->
            when (ask) {
                is LetGoAsk.Wanted ->
                    if (lane.letGo(ask.lent)) {
                        val number = lane.writeNumber
                        val segments = lane.writeSegments
                        val asks =
                            scope.launch {
                                // With no memory for the copy the link ends, as after any throw of its own; the owner waits for that end.
                                recordingThrows {
                                    if (portions.letGo(ask.lent, link, segments, number) == LetGo.Now) ask(LetGoAsk.Done(ask.lent, number))
                                }
                            }
                        // Not the active ones: one that was called off may still read, and the end waits for it.
                        lettingGo = lettingGo.filterNot { it.isCompleted } + asks
                    }
                is LetGoAsk.Done -> lane.letGoInFlight(ask.lent, ask.number)
            }
        }

    private val readAsk = GrantAsk { lane.grantRead(clock.now()) }

    private fun grantRead(): DriverLane.Grant = starved.ask(readAsk)

    private suspend fun readLoop(): Unit =
        recordingThrows {
            val go = SignalWait(readGo)
            while (true) {
                go.await()
                link.read(lane.room, lane.reads)
                signal.post(DriverLane.READ)
            }
        }

    private suspend fun writeLoop(): Unit =
        recordingThrows {
            val go = SignalWait(writeGo)
            while (true) {
                go.await()
                if (lane.writeIsFinish) {
                    link.finish(lane.writes)
                } else {
                    // Asked of the portion and kept in no variable: what is live over a wait is held by every idle connection.
                    portions.portion.turns.holding(Place.Cuts) { portions.begin(lane.writeSegments, lane.writeNumber) }
                    while (portions.portion.isUnderWay) {
                        link.write(portions.portion, lane.writes)
                        if (!lane.writes.isEnded) lane.took(portions.portion)
                        portions.portion.turns.holding(Place.Cuts) { portions.goOn(lane.writes.isEnded) }
                        if (portions.portion.isUnderWay) signal.post(DriverLane.TOOK)
                    }
                }
                signal.post(DriverLane.WRITTEN)
            }
        }

    /** Runs a child's work; what it throws (not a cancellation) is kept for the lane's end first, then rethrown. */
    private inline fun recordingThrows(loop: () -> Unit): Unit =
        try {
            loop()
        } catch (e: Throwable) {
            if (e !is CancellationException) childThrew.compareAndSet(null, e).let { }
            throw e
        }

    /** Runs a timer for the machine's wake time when it is earlier than the one running. */
    private fun arm(timers: CoroutineScope) {
        val at = lane.wakeAt
        if (at >= armedAt) return
        armedAt = at
        timers.launch {
            clock.sleepUntil(Nanos(at))
            signal.post(DriverLane.TIMER)
        }
    }

    private companion object {
        const val GO = 1
    }
}

/** One ask for a grant, made by the lane. */
internal fun interface GrantAsk {
    fun ask(): DriverLane.Grant
}

/**
 * How a lane starved of receive chunks is woken, and only then: the pool's recycle hook ([recycled], any thread) posts
 * [DriverLane.RECYCLED] when the lane flagged that it waits. The lane flags and then asks once more, so a release that
 * came before the flag is seen by that ask and one after it finds the flag: no release is missed, and a release while
 * the lane is fed costs one atomic read.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class StarveLatch(
    private val signal: LaneSignal,
) {
    private val starving = AtomicInt(0)

    /** The pool's recycle hook. */
    fun recycled() {
        if (starving.compareAndSet(1, 0)) signal.post(DriverLane.RECYCLED)
    }

    /** [grant]'s answer; when it is [DriverLane.Grant.Starved], the flag is set and the ask made once more. Lane only. */
    fun ask(grant: GrantAsk): DriverLane.Grant {
        val first = grant.ask()
        if (first != DriverLane.Grant.Starved) return first
        starving.store(1)
        val again = grant.ask()
        if (again != DriverLane.Grant.Starved) starving.store(0)
        return again
    }
}

/**
 * Suspends the one lane of a [LaneSignal] until bits are posted, and answers them. One reusable [Rouse]: a wait
 * allocates only its continuation.
 */
internal class SignalWait(
    private val signal: LaneSignal,
) : Rouse {
    private lateinit var parked: CancellableContinuation<Unit>
    private var taken = 0

    suspend fun await(): Int {
        val now = signal.take()
        if (now != 0) return now
        suspendCancellableCoroutine { c ->
            parked = c
            val bits = signal.takeOrPark(this)
            if (bits != 0) {
                taken = bits
                c.resume(Unit)
            }
        }
        val bits = taken or signal.take()
        taken = 0
        return bits
    }

    override fun rouse() {
        parked.resume(Unit)
    }
}
