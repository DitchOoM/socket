@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.socket.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Nanos
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.internal.io.FactoryChunkMemory
import com.ditchoom.socket.internal.io.ReceiveChunkPool
import com.ditchoom.socket.internal.sansio.LanePhase
import com.ditchoom.socket.internal.sansio.LaneSignal
import com.ditchoom.socket.internal.sansio.PumpBounds
import com.ditchoom.socket.internal.sansio.PumpLane
import com.ditchoom.socket.internal.sansio.Rouse
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeSource

/**
 * Pumps [session] over [link] until the link ends, and answers how. The link is closed when this returns, and on
 * cancellation, which is rethrown. Bounds come from [limits] and [chunkBytes] (one read's room).
 *
 * Three coroutines: the lane runs every turn of the machine and never waits on I/O; one reads, one writes, each
 * handed its next job by the lane through a [LaneSignal], and each reporting back the same way. A slow peer therefore
 * never stops the machine from reading its replies, and nothing waits for a lock.
 */
@InternalSocketApi
suspend fun pumpSession(
    link: PumpLink,
    session: Driven,
    clock: Clock,
    limits: Limits,
    chunkBytes: Int,
): End {
    val bounds =
        PumpBounds(
            chunkBytes = chunkBytes,
            chunks = (limits.maxHeldBytes / chunkBytes).coerceIn(2L, ReceiveChunkPool.MAX_CAPACITY.toLong()).toInt(),
            maxMessageBytes = minOf(limits.maxMessageBytes, Int.MAX_VALUE.toLong()),
            stagingBytes = STAGING_BYTES,
            maxQueuedSendBytes = limits.maxQueuedSendBytes,
        )
    return Pump(link, session, clock, bounds).run()
}

/** One staging buffer: small output of one flush; a larger body is linked by reference instead. */
private const val STAGING_BYTES = 16 * 1024

@OptIn(ExperimentalAtomicApi::class)
private class Pump(
    private val link: PumpLink,
    private val session: Driven,
    private val clock: Clock,
    private val bounds: PumpBounds,
) {
    private val signal = LaneSignal()
    private val laneWait = SignalWait(signal)
    private val readGo = LaneSignal()
    private val writeGo = LaneSignal()
    private val memory = FactoryChunkMemory(BufferFactory.Default)
    private val starved = StarveLatch(signal)
    private val pool = ReceiveChunkPool(bounds.chunkBytes, bounds.chunks, memory, starved::recycled)
    private val stagingA = BufferFactory.Default.allocate(bounds.stagingBytes)
    private val stagingB = BufferFactory.Default.allocate(bounds.stagingBytes)
    private val wake = LaneWake { signal.post(PumpLane.WAKE) }
    private val lane = PumpLane(session, link, pool, memory, bounds, stagingA, stagingB, wake)

    /** The time the running timer posts [PumpLane.TIMER] at, or [PumpLane.NEVER]. */
    private var armedAt = PumpLane.NEVER

    /**
     * What the reader or the writer threw, first: their scope then cancels the lane, which sees only a cancellation. Set
     * before the throw leaves the child, so the lane's cancellation (which that throw causes) comes after it.
     */
    private val childThrew = AtomicReference<Throwable?>(null)

    suspend fun run(): End =
        coroutineScope {
            val reader = launch(start = CoroutineStart.UNDISPATCHED) { readLoop() }
            val writer = launch(start = CoroutineStart.UNDISPATCHED) { writeLoop() }
            // Not a child: a clock whose sleep ignores cancellation (a virtual one) must not hold the link's end.
            val timers = CoroutineScope(coroutineContext + Job())
            // How the machine is ended if the lane stops while the link is open: a bug thrown on the lane is End.Threw.
            var stopped: End = End.WeFinished
            try {
                session.opened(link.info, wake, clock.now())
                lane.start(clock.now())
                while (true) {
                    if (lane.phase != LanePhase.Open) break
                    if (grantRead() == PumpLane.Grant.Go) readGo.post(GO)
                    if (lane.grantWrite() == PumpLane.Grant.Go) writeGo.post(GO)
                    if (lane.phase != LanePhase.Open) break
                    arm(timers)
                    val bits = laneWait.await()
                    if (bits and PumpLane.TIMER != 0) armedAt = PumpLane.NEVER
                    lane.turn(bits, clock.now())
                }
                lane.end
            } catch (e: Throwable) {
                // A bug thrown on the lane, or by the reader or writer (the lane sees that as its scope's cancellation).
                val threw = if (e is CancellationException) childThrew.load() else e
                if (threw != null) stopped = End.Threw(threw)
                throw e
            } finally {
                timers.coroutineContext[Job]!!.cancel()
                withContext(NonCancellable) {
                    if (lane.phase == LanePhase.Open) lane.linkEnded(stopped, clock.now())
                    if (lane.phase == LanePhase.Aborted) link.abort(lane.abortCode)
                    link.close()
                    reader.cancelAndJoin()
                    writer.cancelAndJoin()
                    lane.release()
                    pool.close()
                    stagingA.freeNativeMemory()
                    stagingB.freeNativeMemory()
                }
            }
        }

    private val readAsk = GrantAsk { lane.grantRead(clock.now()) }

    private fun grantRead(): PumpLane.Grant = starved.ask(readAsk)

    private suspend fun readLoop(): Unit =
        recordingThrows {
            val go = SignalWait(readGo)
            while (true) {
                go.await()
                link.read(lane.readInto, lane.reads)
                signal.post(PumpLane.READ)
            }
        }

    private suspend fun writeLoop(): Unit =
        recordingThrows {
            val go = SignalWait(writeGo)
            while (true) {
                go.await()
                if (lane.writeIsFinish) link.finish(lane.writes) else link.write(lane.writeSegments, lane.writes)
                signal.post(PumpLane.WRITTEN)
            }
        }

    /** Runs a child's loop; what it throws (not a cancellation) is kept for the lane's end first, then rethrown. */
    private inline fun recordingThrows(loop: () -> Unit): Unit =
        try {
            loop()
        } catch (e: Throwable) {
            if (e !is CancellationException) childThrew.compareAndSet(null, e)
            throw e
        }

    /** Runs a timer for the machine's wake time when it is earlier than the one running. */
    private fun arm(timers: CoroutineScope) {
        val at = lane.wakeAt
        if (at >= armedAt) return
        armedAt = at
        timers.launch {
            clock.sleepUntil(Nanos(at))
            signal.post(PumpLane.TIMER)
        }
    }

    private companion object {
        const val GO = 1
    }
}

/** One ask for a grant, made by the lane. */
internal fun interface GrantAsk {
    fun ask(): PumpLane.Grant
}

/**
 * How a lane starved of receive chunks is woken, and only then: the pool's recycle hook ([recycled], any thread) posts
 * [PumpLane.RECYCLED] when the lane flagged that it waits. The lane flags and then asks once more, so a release that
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
        if (starving.compareAndSet(1, 0)) signal.post(PumpLane.RECYCLED)
    }

    /** [grant]'s answer; when it is [PumpLane.Grant.Starved], the flag is set and the ask made once more. Lane only. */
    fun ask(grant: GrantAsk): PumpLane.Grant {
        val first = grant.ask()
        if (first != PumpLane.Grant.Starved) return first
        starving.store(1)
        val again = grant.ask()
        if (again != PumpLane.Grant.Starved) starving.store(0)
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

/** The process's monotonic clock: what every socket transport's pump reads. */
@InternalSocketApi
object MonotonicClock : Clock {
    private val origin = TimeSource.Monotonic.markNow()

    override fun now(): Nanos = Nanos(origin.elapsedNow().inWholeNanoseconds)

    override suspend fun sleepUntil(time: Nanos) {
        val wait = time.raw - now().raw
        if (wait > 0) delay(wait.nanoseconds)
    }
}
