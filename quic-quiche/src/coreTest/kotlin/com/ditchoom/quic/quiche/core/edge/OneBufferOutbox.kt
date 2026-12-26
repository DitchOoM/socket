@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.PastEndWriter
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A [SendOutbox] as plain as one can be, for tests only: one native buffer that grows by doubling, every member under one
 * lock, values encoded aside and copied in. It proves the contract's users and its suite depend on no part of
 * [StreamOutbox]. Memory outgrown stays until the queue lets go, so growth never frees an address the loop read; a reset
 * or an end frees at once, so the loop and they must not overlap, as they do not in the contract suite.
 */
internal class OneBufferOutbox(
    private val host: OutboxHost,
    override val stream: QuicStreamId,
    override val gate: SenderGate,
    private val capacity: Int = OUTBOX_CAPACITY,
) : SendOutbox {
    override val sentInline get() = host.sentInline

    override val bufferFactory: BufferFactory get() = host.bufferFactory

    override fun chain(): ChainedWriteBuffer = host.chain()

    override fun chainDone() = host.chainDone()

    private val lock = SynchronizedObject()
    private val state = AtomicReference<OutboxState>(OutboxState.Open)
    private val feed = OutboxFeed(this, host)
    private val listener = AtomicReference<RoomListener>(NoRoomListener)
    private var feedHanded = Handing.Idle
    private var memory: Memory = Memory.Held(host.bufferFactory.allocate(INITIAL.bytes))
    private val outgrown = ArrayList<PlatformBuffer>()

    /** Counts of bytes since the stream began: the head's, the tail's, and that of [memory]'s first byte. */
    private var head = 0L
    private var tail = 0L
    private var base = 0L

    private enum class Handing { Idle, Handed }

    private sealed interface Memory {
        class Held(
            val buffer: PlatformBuffer,
        ) : Memory

        data object Gone : Memory
    }

    override fun queue(
        bytes: ReadBuffer,
        from: Int,
        end: WriteEnd,
    ): Queued {
        when (val open = refusal(host)) {
            is Queued.Ended -> return open
            is SendOpen.Takes -> Unit
        }
        val left = bytes.limit() - from
        if (left == 0) return if (end == WriteEnd.Finish) finishAsked() else Queued.All
        val taking = synchronized(lock) { minOf(capacity - (tail - head).toInt(), left) }
        if (taking <= 0) return Queued.Part
        val all = taking == left
        when (copied(bytes, from, taking, if (all) end else WriteEnd.More)) {
            is Memory.Gone -> return closedRefusal(host)
            is Memory.Held -> Unit
        }
        schedule()
        return if (all) Queued.All else Queued.Part
    }

    override fun queueRest(
        bytes: ReadBuffer,
        from: Int,
        end: WriteEnd,
    ): Queued {
        when (val open = refusal(host)) {
            is Queued.Ended -> return open
            is SendOpen.Takes -> Unit
        }
        val left = bytes.limit() - from
        if (left == 0) return if (end == WriteEnd.Finish) finishAsked() else Queued.All
        when (copied(bytes, from, left, end)) {
            is Memory.Gone -> return closedRefusal(host)
            is Memory.Held -> Unit
        }
        schedule()
        return Queued.All
    }

    override fun <T> place(
        value: T,
        encoder: Encoder<T>,
        end: WriteEnd,
    ): Placed {
        val context = EncodeContext.Empty
        var size =
            encoder.wireSize(value, context).let { wire ->
                if (wire.isExact) {
                    if (wire.min > VALUE_MAX_BYTES.bytes) return Placed.TooLarge(wire.min.toIntClamped())
                    wire.min.toIntClamped()
                } else {
                    encoder.sizeHint(value, context).coerceIn(1, VALUE_MAX_BYTES)
                }
            }
        while (true) {
            val bytes = host.bufferFactory.allocate((maxOf(size, 1)).bytes)
            val room = minOf(bytes.capacity, VALUE_MAX_BYTES)
            val writer = PastEndWriter(bytes, room)
            freedIfThrown({ bytes.freeIfNeeded() }) { encoder.encode(writer, value, context) }
            val needed = writer.needed()
            if (needed <= room) {
                writer.flip()
                return try {
                    copiedWhole(bytes, end)
                } finally {
                    bytes.freeIfNeeded()
                }
            }
            bytes.freeIfNeeded()
            if (needed > VALUE_MAX_BYTES) return Placed.TooLarge(needed)
            size = needed
        }
    }

    /** One value's encoded [bytes], copied in whole while the queue is under its bound. */
    private fun copiedWhole(
        bytes: ReadBuffer,
        end: WriteEnd,
    ): Queued {
        when (val open = refusal(host)) {
            is Queued.Ended -> return open
            is SendOpen.Takes -> Unit
        }
        val length = bytes.remaining()
        if (length > 0 && synchronized(lock) { tail - head >= capacity }) return Queued.Part
        when (copied(bytes, bytes.position(), length, end)) {
            is Memory.Gone -> return closedRefusal(host)
            is Memory.Held -> Unit
        }
        schedule()
        return Queued.All
    }

    /** Copies [length] bytes of [from] at its index [at] to the tail, growing the memory as needed; with [end] Finish, our FIN follows. */
    private fun copied(
        from: ReadBuffer,
        at: Int,
        length: Int,
        end: WriteEnd,
    ): Memory =
        synchronized(lock) {
            val held = memory as? Memory.Held ?: return Memory.Gone
            val into = roomFor(held.buffer, length)
            if (end == WriteEnd.Finish) state.askFinish(tail + length)
            into.position((tail - base).toInt())
            if (length > 0) copyInto(from, at, into, length)
            tail += length
            memory
        }

    private fun roomFor(
        now: PlatformBuffer,
        length: Int,
    ): PlatformBuffer {
        if (tail - base + length <= now.capacity) return now
        val grown = host.bufferFactory.allocate((maxOf(now.capacity * 2, (tail - head).toInt() + length)).bytes)
        NativeBytes.copy(checkedAddress(stream, now) + (head - base), checkedAddress(stream, grown), (tail - head).toInt())
        outgrown += now
        base = head
        memory = Memory.Held(grown)
        return grown
    }

    override fun queuedEver(): Long = synchronized(lock) { tail }

    override fun finishAsked(): Queued.Settled {
        noteEnd(host)
        val asked = synchronized(lock) { state.askFinish(tail) }
        if (asked === Queued.All) schedule()
        return asked
    }

    override fun settled(
        sent: Queued,
        end: WriteEnd,
    ): Queued = sent

    override fun ready(wants: OutboxWants): OutboxReadiness =
        readiness(state.load(), wants, synchronized(lock) { capacity - (tail - head) >= capacity / 4 })

    override fun resetHere() {
        if (state.settle({}) { OutboxState.ResetHere } == StateMove.Stayed) return
        letGo()
        gate.wake(this)
    }

    override fun closing(why: Gone.Over) {
        if (state.closes(why) == StateMove.Moved) gate.wake(this)
    }

    override fun isOpen(): Boolean = state.load() is OutboxState.Open

    override fun report(): String = "one-buffer outbox ${state.load()}"

    override fun listen(room: RoomListener) = listener.store(room)

    private fun schedule() {
        val hand = synchronized(lock) { feedHanded.also { feedHanded = Handing.Handed } }
        if (hand == Handing.Idle) host.handToLoop(feed)
    }

    private var waits = 0

    override fun nextWait(): Int = ++waits

    override fun waitMoved() = schedule()

    override fun fed() = synchronized(lock) { feedHanded = Handing.Idle }

    override fun stateNow(): OutboxState = state.load()

    override fun loopEnters(): GateEntry = synchronized(lock) { if (memory is Memory.Held) GateEntry.In else GateEntry.Closed }

    override fun loopLeaves() = gate.wake(this)

    override fun headPiece(): Int = synchronized(lock) { (tail - head).toInt() }

    override fun headAt(): Long = synchronized(lock) { head }

    override fun headAddress(): Long =
        synchronized(lock) {
            val held = memory as Memory.Held
            checkedAddress(stream, held.buffer) + (head - base)
        }

    override fun handed(length: Int) {
        synchronized(lock) { head += length }
        gate.wake(this)
        listener.load().roomMade()
    }

    override fun finTaken() = state.store(OutboxState.FinTaken)

    override fun letGo() =
        synchronized(lock) {
            when (val now = memory) {
                is Memory.Held -> now.buffer.freeIfNeeded()
                is Memory.Gone -> Unit
            }
            memory = Memory.Gone
            outgrown.forEach { it.freeIfNeeded() }
            outgrown.clear()
        }

    override fun over(why: Gone.Over) {
        if (state.settle({}) { OutboxState.Over(why) } == StateMove.Stayed) return
        letGo()
        gate.wake(this)
    }

    private companion object {
        const val INITIAL = 1_024
    }
}
