@file:OptIn(InternalBufferApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TooLarge
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Where a frame callback or handler replies: a reply is queued and goes out when the pass that called it ends, in one send for
 * all of them.
 */
interface TcpReply {
    /**
     * Queues all of [bytes] (read in place, never moved) or none: [Busy] ([BusyKind.Queue]) when the replies queued in this
     * pass or still going out leave no room for them, [TooLarge] for bytes that no pass takes whole. Never suspends.
     */
    fun trySend(bytes: ReadBuffer): Outcome<Unit>

    /**
     * Encodes [value] with [encoder] into the queue, all of it or none, with the answers of [trySend] of its bytes. The
     * encoder must state a size ([Encoder.wireSize] with a maximum): a value of unknown size is [TooLarge].
     */
    fun <V> trySend(
        value: V,
        encoder: Encoder<V>,
    ): Outcome<Unit>

    /**
     * Queues all of [bytes]; when the queue has no room it sends what is queued and waits until the socket took it. Returns
     * without suspending whenever there is room, which is every time the peer reads as fast as it writes.
     *
     * Returns [Unit], so a handler whose last call is a `send` makes it a tail call: the compiler builds no continuation for
     * the handler, and a frame whose reply finds room costs nothing (see the design note suspend-handler-on-loop-2026-12-18).
     * Bytes no pass can take whole throw [ReplyTooLarge], which ends the connection like anything a handler throws.
     */
    suspend fun send(bytes: ReadBuffer)

    /** [send] of [value] encoded with [encoder], which must state a maximum size ([ReplyTooLarge] otherwise). */
    suspend fun <V> send(
        value: V,
        encoder: Encoder<V>,
    )
}

/** A reply of [bytes] (at least, for a size the encoder does not bound) where a pass has room for [room]: a bug of the caller's. */
class ReplyTooLarge(
    val bytes: Long,
    val room: Long,
) : IllegalArgumentException("a reply of $bytes bytes where a pass has room for $room")

/** Who sends a [ReplyQueue]'s queued replies when a [TcpReply.send] needs room: the feed, on the thread the handler is on. */
internal fun interface RoomMaker {
    suspend fun sendQueued()
}

/**
 * A pass's replies, packed into one buffer made from the injected factory the first time one is queued. The buffer is the
 * connection thread's while it is filled, and the socket's from [takeOwed] until [released].
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ReplyQueue(
    private val memory: BufferFactory,
    private val capacity: Int,
) : TcpReply {
    private var buffer: PlatformBuffer? = null
    private val sending = AtomicBoolean(false)

    /** A [send] waiting for the socket to give the buffer back. At most one: frames are handled one at a time. */
    private val waiter = AtomicReference<CancellableContinuation<Unit>?>(null)

    /** Set once by the feed, before the first frame. */
    var roomMaker: RoomMaker = RoomMaker { }

    override fun trySend(bytes: ReadBuffer): Outcome<Unit> {
        val size = bytes.remaining()
        if (size > capacity) return Outcome.failed(TooLarge(size.toLong(), capacity.toLong()))
        val room = roomFor(size) ?: return BUSY
        room.write(bytes, bytes.position(), size)
        return Outcome.Ok
    }

    override fun <V> trySend(
        value: V,
        encoder: Encoder<V>,
    ): Outcome<Unit> {
        val max = maxOf(value, encoder)
        if (max < 0 || max > capacity) return tooLarge(value, encoder, max)
        val room = roomFor(max.toInt()) ?: return BUSY
        encoder.encode(room, value, EncodeContext.Empty)
        return Outcome.Ok
    }

    // Both sends call another suspend function only in tail position: no state machine, nothing allocated when there is room.
    override suspend fun send(bytes: ReadBuffer) {
        val size = bytes.remaining()
        if (size > capacity) throw ReplyTooLarge(size.toLong(), capacity.toLong())
        val room = roomFor(size) ?: return sendWhenRoom(bytes, size)
        room.write(bytes, bytes.position(), size)
    }

    override suspend fun <V> send(
        value: V,
        encoder: Encoder<V>,
    ) {
        val max = maxOf(value, encoder)
        if (max < 0 || max > capacity) throw tooLargeReply(value, encoder, max)
        val room = roomFor(max.toInt()) ?: return sendWhenRoom(value, encoder, max.toInt())
        encoder.encode(room, value, EncodeContext.Empty)
    }

    private suspend fun sendWhenRoom(
        bytes: ReadBuffer,
        size: Int,
    ) {
        while (true) {
            makeRoom()
            val room = roomFor(size) ?: continue
            room.write(bytes, bytes.position(), size)
            return
        }
    }

    private suspend fun <V> sendWhenRoom(
        value: V,
        encoder: Encoder<V>,
        max: Int,
    ) {
        while (true) {
            makeRoom()
            val room = roomFor(max) ?: continue
            encoder.encode(room, value, EncodeContext.Empty)
            return
        }
    }

    /** Sends what is queued (unless the socket still has an earlier send), then waits until the socket gave the buffer back. */
    private suspend fun makeRoom() {
        if (!sending.load()) roomMaker.sendQueued()
        if (!sending.load()) return
        suspendCancellableCoroutine { waiting ->
            waiter.store(waiting)
            // The socket may have given it back between the check and the store.
            if (!sending.load()) waiter.exchange(null)?.resume(Unit) { _, _, _ -> }
        }
    }

    private fun <V> maxOf(
        value: V,
        encoder: Encoder<V>,
    ): Long =
        encoder.wireSize(value, EncodeContext.Empty).fold(
            exact = { it.inWholeBytes },
            atLeast = { _, _ -> -1L },
            atMost = { most, _ -> most.inWholeBytes },
            between = { _, most, _ -> most.inWholeBytes },
        )

    private fun <V> leastOf(
        value: V,
        encoder: Encoder<V>,
        max: Long,
    ): Long = if (max < 0) encoder.wireSize(value, EncodeContext.Empty).min.inWholeBytes else max

    private fun <V> tooLarge(
        value: V,
        encoder: Encoder<V>,
        max: Long,
    ): Outcome<Unit> = Outcome.failed(TooLarge(leastOf(value, encoder, max), capacity.toLong()))

    private fun <V> tooLargeReply(
        value: V,
        encoder: Encoder<V>,
        max: Long,
    ) = ReplyTooLarge(leastOf(value, encoder, max), capacity.toLong())

    /** The buffer to write [size] more bytes into, or null while the socket still has the last pass's or the queue is full. */
    private fun roomFor(size: Int): PlatformBuffer? {
        if (sending.load()) return null
        val own = buffer ?: memory.allocate(capacity.bytes).also { buffer = it }
        return if (own.remaining() >= size) own else null
    }

    /** The replies queued, ready to send, or null when there are none. */
    fun takeOwed(): PlatformBuffer? {
        // While the socket still has the last ones, the buffer is the socket's: its position is how far the send got.
        if (sending.load()) return null
        val own = buffer ?: return null
        if (own.position() == 0) return null
        own.resetForRead()
        sending.store(true)
        return own
    }

    /** The socket is done with what [takeOwed] gave: the queue starts again, and a [send] waiting for room goes on. */
    fun released() {
        val own = buffer ?: return
        own.resetForWrite()
        sending.store(false)
        if (waiter.load() != null) waiter.exchange(null)?.resume(Unit) { _, _, _ -> }
    }

    fun free() {
        buffer?.freeIfNeeded()
        buffer = null
    }

    private companion object {
        val BUSY: Outcome<Unit> = Outcome.failed(Busy(BusyKind.Queue))
    }
}
