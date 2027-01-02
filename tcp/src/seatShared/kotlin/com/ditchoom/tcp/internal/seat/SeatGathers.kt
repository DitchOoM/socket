@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.CancelledCaller
import com.ditchoom.io.chunk.GatherSink
import com.ditchoom.io.chunk.GatherStart
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.PendingWrite
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopClock
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.tcp.NoLimitReason
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import kotlin.concurrent.Volatile

/** Where a seat's gathers stand between drives: nothing owed, owed and waiting for writability, or handed to the loop. */
private enum class Parked { No, Writable, Handed }

/** How the link's last gather went: one write ([Quiet]) or several ([Contended]). */
private enum class Contention { Quiet, Contended }

/**
 * A [PackingWriter]'s gathers on a non-blocking socket, written by whoever owns the writer's queue: the
 * caller whose write found the link free writes inline, and keeps writing what queued meanwhile while each gather
 * empties (the adaptive drain), for at most [CALLER_GATHERS] gathers; then, or when the socket's send buffer is full,
 * the loop takes over. So a lone write costs one `write` on the caller's thread and no hand-off, and a busy link
 * packs many writes per `writev` without a caller ever being held for long.
 *
 * Every field belongs to the queue's owner, one thread at a time; ownership moves from a caller to the loop only by a
 * task through the loop's inbox, whose compare-and-set orders it.
 */
internal class SeatGathers(
    private val channel: Writev,
    private val loopSide: WriteInterest,
    /** Gathers a caller writes before the loop takes over. */
    private val callerGathers: Int = CALLER_GATHERS,
    coalescing: WriteCoalescing,
    clock: LoopClock = LoopClock.System,
    /** Where an adaptive link's gauge starts: the transport's belief about this OS ([SendCost.startFor]). */
    start: SendCostLevel = SendCostLevel.Cheap,
    /** Who keeps what this connection leaves unsent in the kernel within its limit: fixed when the socket opens. */
    private val limit: UnsentLimit = UnsentLimit.PlatformKept(NoLimitReason.UnsupportedHost("unspecified")),
    /** Told of every write call and how it returned: a write may be the one call the socket tells how the connection ended. */
    private val ends: StreamEnds = StreamEnds(),
    /** Where the copy lives that a write goes on from once its caller has its memory back: the connection's injected factory. */
    override val copies: BufferFactory = BufferFactory.managed(),
) : GatherSink {
    private val cost: SendCost = coalescing.gauge(clock, start)

    /** Whether the kernel's unsent bytes are limited here: a connection the platform keeps reads no clock to wait. */
    private val limited get() = limit !is UnsentLimit.PlatformKept

    lateinit var writer: PackingWriter

    private var sources = arrayOfNulls<ReadBuffer>(INITIAL_SOURCES)

    @Volatile
    private var parked = Parked.No

    /** Loop thread: whether a gather waits for the loop, so a message may be part out. */
    val owes: Boolean get() = parked != Parked.No

    /** The queue's owner's: handed from one owner to the next by the queue's compare-and-set, like the batch. */
    private var contention = Contention.Quiet

    /** The queue's owner's: the bytes the kernel took in all. */
    private var written = 0L

    /**
     * A caller on a quiet link writes at once (one system call, no hop). On a contended one it waits out one turn of
     * its dispatcher first: an inline write is in flight for a single system call, too short for the writers it just
     * completed (queued on its own thread) to queue behind it, so without the turn each of them writes alone.
     * While the link's sends are cheap ([SendCost]) it always writes at once.
     */
    override val start: GatherStart
        get() =
            if (cost.level == SendCostLevel.Dear && contention == Contention.Contended && !loopSide.onLoop) {
                GatherStart.AfterCallersTurn
            } else {
                GatherStart.Now
            }

    /** Read per write: while the link's sends are cheap the writer takes the immediate path, with no deferral's state. */
    override val mayDefer: GatherStart
        get() = if (cost.level == SendCostLevel.Dear) GatherStart.AfterCallersTurn else GatherStart.Now

    /** The queue's new owner (a caller whose write found the link free) writes the gather now, then drains. */
    override fun gather(
        first: PendingWrite,
        count: Int,
    ) = drive(if (loopSide.onLoop) LOOP_GATHERS else callerGathers)

    /** Loop thread: the socket can take bytes again, or a hand-off reached the loop. What queued meanwhile joins the gather. */
    fun resume() {
        if (parked == Parked.No) return
        if (limited && parked == Parked.Writable) {
            val now = cost.clock.nanos()
            limit.woken(now, loopSide.readySince(now))
        }
        parked = Parked.No
        // A caller that gave up while the gather waited for the loop: its write is settled before the gather is built.
        if (writer.abandonedPending && !writer.sweepOwned()) return
        writer.joinQueued()
        drive(LOOP_GATHERS)
    }

    /**
     * Loop thread: how many bytes went out to the peer, in all. A kernel that does not say what it holds is asked with the write that waits:
     * it takes bytes long before it calls the socket writable.
     */
    fun sentOut(): Long {
        val unsent = limit.unsentNow()
        if (unsent >= 0L) return written - unsent
        if (!limited && parked == Parked.Writable) resume()
        return written
    }

    /**
     * Loop thread: a caller gave up on a write in a gather. While the gather waits for the loop (parked) the loop owns it
     * and no call is in progress, so the write is settled now; while an owner is driving it settles the write itself,
     * between its calls ([PackingWriter.advance]), and this does nothing.
     */
    fun sweep() {
        if (parked == Parked.No) return
        parked = Parked.No
        if (writer.sweepOwned()) drive(LOOP_GATHERS)
    }

    /** Loop thread: the seat is going away; a gather waiting for the loop fails with [cause]. */
    fun abandon(cause: Throwable) {
        if (parked == Parked.No) return
        parked = Parked.No
        writer.gatherFailed(cause)
    }

    /**
     * Writes the writer's staged gather, then the next while [PackingWriter.advance] stages one, for at most [budget]
     * gathers. Once advance says the queue went idle this owner touches nothing more: the next write owns it.
     */
    private fun drive(budget: Int) {
        var left = budget
        while (true) {
            // The link was ended for a message that is part out: nothing more goes to it. Its gather fails with the link, so the caller that
            // gave up hears that a part of it is out, and no byte follows the part on a connection that is being reset.
            if (cut) return writer.gatherFailed(TransportException(ClosedFault.WriteCancelledInFlight))
            if (left-- == 0) return handOff()
            val count = writer.stagedCount
            val first = writer.stagedFirst
            val asked = load(first, count)
            val allowed = limit.allow(asked)
            val timed = cost.due()
            val began = if (timed) cost.clock.nanos() else 0L
            // A gather held back by the limit makes no call on the operating system, so it is no call to count.
            if (allowed > 0L) writer.tally.osCall(count, asked)
            ends.writeBegins()
            val written =
                try {
                    when {
                        // At the limit: nothing goes to the kernel, and the wait is the one a full send buffer makes.
                        allowed <= 0L -> 0L
                        allowed >= asked -> channel.write(sources, count)
                        else -> channel.writeCapped(sources, count, allowed)
                    }
                } catch (e: TransportException) {
                    // Before the writer hears of it: whoever saw the write fail must find the same end in a read.
                    ends.writeFailed(e)
                    clear(count)
                    writer.gatherFailed(e)
                    return
                } catch (e: Throwable) {
                    // Not the socket's word (a bug): no read may wait for this call.
                    ends.writeReturned()
                    throw e
                }
            ends.writeReturned()
            limit.wrote(written)
            this.written += written
            if (timed) cost.record(cost.clock.nanos() - began)
            clear(count)
            contention = if (count > 1 && writer.callersIn(first, count) > 1) Contention.Contended else Contention.Quiet
            if (!writer.advance(written)) return
            if (written < asked) {
                // The send buffer is full, or the unsent limit is met: the rest waits for the loop to see the socket writable.
                if (limited) limit.parked(cost.clock.nanos())
                parked = Parked.Writable
                loopSide.armWrite()
                // A caller may have given up after this owner last looked and before it parked: nobody else would see it.
                if (writer.abandonedPending) loopSide.sweepSoon()
                return
            }
        }
    }

    private fun handOff() {
        parked = Parked.Handed
        loopSide.handOff()
        if (writer.abandonedPending) loopSide.sweepSoon()
    }

    private fun load(
        first: PendingWrite,
        count: Int,
    ): Long {
        if (sources.size < count) sources = arrayOfNulls(maxOf(count, sources.size * 2))
        var w = first
        var asked = 0L
        for (i in 0 until count) {
            val bytes = w.buffer
            sources[i] = bytes
            asked += bytes.remaining()
            if (i + 1 < count) w = w.nextInBatch!!
        }
        return asked
    }

    /** The written buffers are the callers' again: hold no reference to them. */
    private fun clear(count: Int) {
        for (i in 0 until count) sources[i] = null
    }

    /**
     * Set once a deadline passed on a write that is partly out ([takenCancelled]): the link ends, and the gather with it. It is read by whoever
     * drives the gather next, which may be this very turn, since the sweep that ends the link runs between two calls of the gather.
     */
    @Volatile
    private var cut = false

    /** A deadline passed on a write that is partly out: the link ends, which ends the gather. */
    override fun takenCancelled() {
        cut = true
        loopSide.closeLink()
    }

    /** A caller gave up on a write in a gather: the loop settles it when the gather is parked, else its owner does between its calls. */
    override fun abandoned(expired: Boolean) = loopSide.sweepSoon()

    /**
     * A write's memory is read by whichever thread owns the gather, in a `writev` of the channel. Closing the channel does
     * not end that read on every platform: JDK 11+ waits for a write in progress, but Android's `SocketChannelImpl` (every
     * release) closes without taking its write lock, so the caller would return, and free or reuse its buffer, under the
     * kernel's copy. So a caller that gave up waits until its write is settled between two calls of the gather (withdrawn when
     * no byte of it is out, else finished from a copy of what is unsent): the wait ends with the call in progress, or at once
     * when the gather is parked on the loop.
     */
    override val cancelledCaller: CancelledCaller get() = CancelledCaller.WaitsForTheGather

    internal companion object {
        /** Gathers a caller writes before the loop takes over (the prototype's measured knee). */
        const val CALLER_GATHERS = 16

        /** Gathers the loop writes before it lets its other channels have a turn. */
        const val LOOP_GATHERS = 64

        private const val INITIAL_SOURCES = 16
    }
}

/**
 * A non-blocking gathering write: the first [count] of [sources], as many bytes as the socket takes now. A failure of the
 * socket is thrown as a [TransportException].
 */
internal fun interface Writev {
    @Throws(TransportException::class)
    fun write(
        sources: Array<ReadBuffer?>,
        count: Int,
    ): Long

    /**
     * [write] of at most [max] bytes of the first [count] of [sources]: what an unsent limit that only counts asks for. A
     * channel that cannot cap a write writes all of it, and its limit is then only the kernel's own.
     */
    @Throws(TransportException::class)
    fun writeCapped(
        sources: Array<ReadBuffer?>,
        count: Int,
        max: Long,
    ): Long = write(sources, count)
}

/** The seat's side of writing: where it is, and what it asks of the loop. */
internal interface WriteInterest {
    val onLoop: Boolean

    /** Owner only: turn write interest on; [SeatGathers.resume] runs when the socket is writable. */
    fun armWrite()

    /** Owner only: let the loop run [SeatGathers.resume] on its next turn. */
    fun handOff()

    /** Loop thread: when a seat that became ready at [now] could first have been seen by the loop (see `ChannelLoop.readySince`). */
    fun readySince(now: Long): Long = now

    /** Any thread: run [SeatGathers.sweep] on the loop. */
    fun sweepSoon() = Unit

    /** Any thread: close the channel now. */
    fun closeLink()
}

/** One look, on the loop, at the writes whose callers want out ([SeatGathers.sweep]). */
internal class SweepTask(
    private val gathers: SeatGathers,
) : LoopTask() {
    override fun run(loop: ChannelLoop) = gathers.sweep()

    override fun gone(end: LoopStopped) = Unit
}
