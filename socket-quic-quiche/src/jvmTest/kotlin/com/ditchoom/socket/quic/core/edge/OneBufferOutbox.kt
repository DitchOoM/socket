@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.InternalQuicApi
import com.ditchoom.socket.quic.LentBuffer
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.core.stream.WriteEnd
import com.ditchoom.socket.quic.core.udp.NativeBytes
import com.ditchoom.socket.quic.core.udp.PastEndWriter
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A [SendOutbox] as plain as one can be, for tests only: one native buffer that grows by doubling, every member under one
 * lock, hand-overs copied in. It proves the contract's users and its suite depend on no part of [StreamOutbox]. Memory
 * outgrown stays until the queue lets go, so growth never frees an address the loop read; a reset or an end frees at
 * once, so the loop and they must not overlap, as they do not in the contract suite.
 */
internal class OneBufferOutbox(
    private val host: OutboxHost,
    override val stream: QuicStreamId,
    override val gate: SenderGate,
    private val capacity: Int = OUTBOX_CAPACITY,
) : SendOutbox {
    private val lock = Any()
    private val state = AtomicReference<OutboxState>(OutboxState.Open)
    private val feed = OutboxFeed(this)
    private val listener = AtomicReference<RoomListener>(NoRoomListener)
    private var feedHanded = Handing.Idle
    private var memory: Memory = Memory.Held(host.bufferFactory.allocate(INITIAL))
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

    override fun <T> place(
        value: T,
        encoder: Encoder<T>,
        end: WriteEnd,
    ): Placed = placeLent(value, encoder, end)

    override fun handOver(
        lent: LentBuffer,
        end: WriteEnd,
    ): Queued {
        when (val open = refusal(host)) {
            is Queued.Ended -> return open
            is SendOpen.Takes -> Unit
        }
        val length = lent.bytes.remaining()
        if (length > 0 && synchronized(lock) { tail - head >= capacity }) return Queued.Part
        when (copied(lent.bytes, lent.bytes.position(), length, end)) {
            is Memory.Gone -> return closedRefusal(host)
            is Memory.Held -> Unit
        }
        lent.bytes.freeIfNeeded()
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
        val grown = host.bufferFactory.allocate(maxOf(now.capacity * 2, (tail - head).toInt() + length))
        NativeBytes.copy(checkedAddress(stream, now) + (head - base), checkedAddress(stream, grown), (tail - head).toInt())
        outgrown += now
        base = head
        memory = Memory.Held(grown)
        return grown
    }

    override fun queuedEver(): Long = synchronized(lock) { tail }

    @OptIn(InternalQuicApi::class)
    override fun lend(size: Int): LentBuffer = LentBuffer(host.bufferFactory.allocate(size))

    override fun finishAsked(): Queued.Settled {
        noteEnd(host)
        val asked = synchronized(lock) { state.askFinish(tail) }
        if (asked === Queued.All) schedule()
        return asked
    }

    override fun ready(wants: OutboxWants): OutboxReadiness =
        readiness(state.load(), wants, synchronized(lock) { capacity - (tail - head) >= capacity / 4 })

    override fun resetHere() {
        if (state.settle { OutboxState.ResetHere } == StateMove.Stayed) return
        letGo()
        gate.wake(this)
    }

    override fun isOpen(): Boolean = state.load() is OutboxState.Open

    override fun report(): String = "one-buffer outbox ${state.load()}"

    override fun listen(room: RoomListener) = listener.store(room)

    private fun schedule() {
        val hand = synchronized(lock) { feedHanded.also { feedHanded = Handing.Handed } }
        if (hand == Handing.Idle) host.handToLoop(feed)
    }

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

    override fun over(why: StreamSend.NotSent.Over) {
        if (state.settle { OutboxState.Over(why) } == StateMove.Stayed) return
        letGo()
        gate.wake(this)
    }

    private companion object {
        const val INITIAL = 1_024
    }
}

/**
 * [SendOutbox.place] as a [SendOutbox.lend] and a [SendOutbox.handOver]: encodes [value] into lent memory, through a
 * [PastEndWriter], and hands it over whole. A value larger than the memory first lent is encoded once more into memory
 * of the size it needs. What [encoder] throws frees the memory and is rethrown unchanged.
 */
internal fun <T> SendOutbox.placeLent(
    value: T,
    encoder: Encoder<T>,
    end: WriteEnd,
): Placed {
    val context = EncodeContext.Empty
    var size =
        when (val wire = encoder.wireSize(value, context)) {
            is WireSize.Exact -> if (wire.bytes > VALUE_MAX_BYTES) return Placed.TooLarge(wire.bytes) else wire.bytes
            is WireSize.BackPatch -> encoder.sizeHint(value, context).coerceIn(1, VALUE_MAX_BYTES)
        }
    while (true) {
        val lent = lend(maxOf(size, 1))
        val bytes = lent.bytes
        bytes.resetForWrite()
        val room = minOf(bytes.capacity, VALUE_MAX_BYTES)
        val writer = PastEndWriter(bytes, room)
        freedIfThrown({ bytes.freeIfNeeded() }) { encoder.encode(writer, value, context) }
        val needed = writer.needed()
        if (needed <= room) {
            writer.flip()
            val queued = handOver(lent, end)
            when (queued) {
                is Queued.All -> Unit
                is Queued.Part, is Queued.Ended -> bytes.freeIfNeeded()
            }
            return queued
        }
        bytes.freeIfNeeded()
        if (needed > VALUE_MAX_BYTES) return Placed.TooLarge(needed)
        size = needed
    }
}
