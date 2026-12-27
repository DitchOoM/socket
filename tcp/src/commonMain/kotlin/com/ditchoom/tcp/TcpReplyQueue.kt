@file:OptIn(InternalBufferApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.encodeToPlatformBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TooLarge
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Where a frame handler replies. A reply is queued and goes out when the pass that made it ends, in one send for all of them.
 *
 * Every [send] returns [Unit] and never fails: a reply that finds no room waits until the socket took what is queued (the peer
 * is behind, and the connection stops reading meanwhile), and a reply too big for the connection's reply buffer leaves from
 * memory of its own. A handler whose last call is a [send] is a tail call: it costs nothing when there is room.
 *
 * The queue's buffer is the connection's own: it starts small, grows to what the replies need and shrinks again when they no
 * longer do, from the buffer factory the connection was given, never past the cap set in `receiveFrames`.
 */
@SubclassOptInRequired(InternalSocketApi::class)
interface TcpReply {
    /**
     * Queues all of [bytes] (read in place, never moved) or none: [Busy] ([BusyKind.Queue]) when the replies queued in this
     * pass or still going out leave no room for them, [TooLarge] for bytes that no queue takes whole. Never suspends.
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
     * Lends the queue's buffer to [write], which writes at most [maxBytes] into it: nothing is copied. All of it or none
     * ([Busy], [TooLarge] as for [trySend] of that many bytes). Never suspends.
     */
    fun trySend(
        maxBytes: ByteCount,
        write: (WriteBuffer) -> Unit,
    ): Outcome<Unit>

    /**
     * Queues all of [bytes]. Small ones are copied into the queue (a few KiB at most); larger ones are written from where they are,
     * in one gather behind what is queued, and this returns once the socket took them: [bytes] must stay unchanged until then.
     * Returns without suspending whenever there is room, which is every time the peer reads as fast as it writes.
     *
     * Returns [Unit], so a handler whose last call is a `send` makes it a tail call: the compiler builds no continuation for
     * the handler (see the design note suspend-handler-on-loop-2026-12-18).
     */
    suspend fun send(bytes: ReadBuffer)

    /** [send] of [value] encoded with [encoder] straight into the queue: no copy. A value too big for the queue is encoded into memory of its own. */
    suspend fun <V> send(
        value: V,
        encoder: Encoder<V>,
    )

    /**
     * [send] of what [write] writes into the queue's buffer: [write] gets a buffer with room for [maxBytes], writes at most that many
     * and nothing is copied afterwards. When [maxBytes] is more than the queue ever holds, [write] gets memory of its own that leaves
     * from where it is.
     */
    suspend fun send(
        maxBytes: ByteCount,
        write: (WriteBuffer) -> Unit,
    )
}

/** What the reply queue asks of its feed: to send what is queued, and to write a big reply without copying it. */
internal interface ReplyRoute {
    /** Sends what is queued, on the thread the handler is on (the connection's, in its pass, or a worker). */
    suspend fun sendQueued()

    /** Writes [queued] (when there is any), then all of [bytes], and returns once the socket took them. */
    suspend fun writeLarge(
        queued: PlatformBuffer?,
        bytes: ReadBuffer,
    )

    object None : ReplyRoute {
        override suspend fun sendQueued() {}

        override suspend fun writeLarge(
            queued: PlatformBuffer?,
            bytes: ReadBuffer,
        ) {}
    }
}

/** What a [ReplyQueue] has become: its buffer's size follows the replies, within [ReplyQueue.cap]. */
internal class ReplySizing(
    val cap: Int,
) {
    /** The size the next buffer is made at. */
    var size: Int = minOf(MIN_SIZE, cap)

    /** A reply found the buffer full while it held others: the next buffer is twice as big. */
    var pressure = false

    /** Passes in a row that used at most a quarter of the buffer. */
    var thin = 0

    /** Called as a pass's replies went out, [used] bytes of them. Answers whether the buffer is to be made again at [size]. */
    fun passed(used: Int): Boolean {
        if (pressure && size < cap) {
            pressure = false
            thin = 0
            size = minOf(cap, size * 2)
            return true
        }
        pressure = false
        if (size > MIN_SIZE && used.toLong() * 4 <= size) {
            if (++thin >= SHRINK_AFTER) {
                thin = 0
                size = maxOf(minOf(MIN_SIZE, cap), size / 2)
                return true
            }
        } else {
            thin = 0
        }
        return false
    }

    /** A reply of [need] bytes found a buffer too small even when empty: the size it needs, within the cap. */
    fun fit(need: Int) {
        if (size >= need) return
        var next = size
        while (next < need && next < cap) next = if (next > cap / 2) cap else next * 2
        size = minOf(maxOf(next, size), cap)
    }

    companion object {
        const val MIN_SIZE = 1_024

        /** Quiet passes in a row before the buffer halves. */
        const val SHRINK_AFTER = 256
    }
}

/**
 * A pass's replies, packed into one buffer made from the injected factory the first time one is queued and sized by what the
 * replies need. The buffer is the connection thread's while it is filled, and the socket's from [takeOwed] until [released].
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ReplyQueue(
    private val memory: BufferFactory,
    cap: Int,
    /** The most a reply is copied into the queue: above it, the reply is written from where it is. */
    private val copyLimit: Int = minOf(COPY_LIMIT, cap),
) : TcpReply {
    private val sizing = ReplySizing(cap)
    private val cap = cap
    private var buffer: PlatformBuffer? = null
    private var lastUsed = 0
    private val sending = AtomicBoolean(false)

    /** A [send] waiting for the socket to give the buffer back. At most one: frames are handled one at a time. */
    private val waiter = AtomicReference<CancellableContinuation<Unit>?>(null)

    /** Set once by the feed, before the first frame. */
    var route: ReplyRoute = ReplyRoute.None

    /** The bytes the queue's buffer can hold now: what a test of the adaptive size reads. */
    val bufferBytes: Int get() = buffer?.capacity ?: 0

    override fun trySend(bytes: ReadBuffer): Outcome<Unit> {
        val size = bytes.remaining()
        if (size > cap) return Outcome.failed(TooLarge(size.toLong(), cap.toLong()))
        val room = roomFor(size) ?: return BUSY
        room.write(bytes, bytes.position(), size)
        return Outcome.Ok
    }

    override fun <V> trySend(
        value: V,
        encoder: Encoder<V>,
    ): Outcome<Unit> {
        val max = maxOf(value, encoder)
        if (max < 0 || max > cap) return tooLarge(value, encoder, max)
        val room = roomFor(max.toInt()) ?: return BUSY
        encoder.encode(room, value, EncodeContext.Empty)
        return Outcome.Ok
    }

    override fun trySend(
        maxBytes: ByteCount,
        write: (WriteBuffer) -> Unit,
    ): Outcome<Unit> {
        val max = maxBytes.inWholeBytes
        if (max > cap) return Outcome.failed(TooLarge(max, cap.toLong()))
        val room = roomFor(max.toInt()) ?: return BUSY
        fill(room, max.toInt(), write)
        return Outcome.Ok
    }

    // The sends call another suspend function only in tail position: no state machine, nothing allocated when there is room.
    override suspend fun send(bytes: ReadBuffer) {
        val size = bytes.remaining()
        if (size > copyLimit) return sendLarge(bytes, null)
        val room = roomFor(size) ?: return sendWhenRoom(bytes, size)
        room.write(bytes, bytes.position(), size)
    }

    override suspend fun <V> send(
        value: V,
        encoder: Encoder<V>,
    ) {
        val max = maxOf(value, encoder)
        if (max < 0 || max > cap) return sendEncodedOnItsOwn(value, encoder)
        val room = roomFor(max.toInt()) ?: return sendWhenRoom(value, encoder, max.toInt())
        encoder.encode(room, value, EncodeContext.Empty)
    }

    override suspend fun send(
        maxBytes: ByteCount,
        write: (WriteBuffer) -> Unit,
    ) {
        val max = maxBytes.inWholeBytes
        if (max > cap) return sendWrittenOnItsOwn(max, write)
        val room = roomFor(max.toInt()) ?: return sendWhenRoom(max.toInt(), write)
        fill(room, max.toInt(), write)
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

    private suspend fun sendWhenRoom(
        max: Int,
        write: (WriteBuffer) -> Unit,
    ) {
        while (true) {
            makeRoom()
            val room = roomFor(max) ?: continue
            fill(room, max, write)
            return
        }
    }

    /** Lends [room] to [write] for at most [max] bytes; what [write] wrote stays queued, and what a throwing [write] wrote is dropped. */
    private fun fill(
        room: PlatformBuffer,
        max: Int,
        write: (WriteBuffer) -> Unit,
    ) {
        val start = room.position()
        val limit = room.limit()
        room.setLimit(start + max)
        try {
            write(room)
        } catch (thrown: Throwable) {
            room.position(start)
            throw thrown
        } finally {
            room.setLimit(limit)
        }
    }

    private suspend fun <V> sendEncodedOnItsOwn(
        value: V,
        encoder: Encoder<V>,
    ) {
        val own = encoder.encodeToPlatformBuffer(value, memory)
        sendLarge(own, own)
    }

    private suspend fun sendWrittenOnItsOwn(
        max: Long,
        write: (WriteBuffer) -> Unit,
    ) {
        val own = memory.allocate(max.toInt().bytes)
        try {
            write(own)
            own.resetForRead()
        } catch (thrown: Throwable) {
            own.freeIfNeeded()
            throw thrown
        }
        sendLarge(own, own)
    }

    /**
     * Writes [bytes] from where they are, behind what is queued and in one gather with it, and returns once the socket took them.
     * [owned] is freed once nothing reads it any more.
     */
    private suspend fun sendLarge(
        bytes: ReadBuffer,
        owned: PlatformBuffer?,
    ) {
        try {
            // What the socket still has of the queue goes first, in its order: nothing of ours overtakes it.
            while (sending.load()) makeRoom()
            val queued = takeOwed()
            try {
                route.writeLarge(queued, bytes)
            } finally {
                if (queued != null) released()
            }
        } finally {
            owned?.freeIfNeeded()
        }
    }

    /** Sends what is queued (unless the socket still has an earlier send), then waits until the socket gave the buffer back. */
    private suspend fun makeRoom() {
        if (!sending.load()) route.sendQueued()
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
    ): Outcome<Unit> = Outcome.failed(TooLarge(leastOf(value, encoder, max), cap.toLong()))

    /**
     * The buffer to write [need] more bytes into, or null while the socket still has the last pass's or the queue is full. A queue
     * that holds nothing and is too small for [need] is made again, bigger.
     */
    private fun roomFor(need: Int): PlatformBuffer? {
        if (sending.load()) return null
        var own = buffer
        if (own == null || (own.position() == 0 && own.remaining() < need)) {
            if (own != null) own.freeIfNeeded()
            sizing.fit(need)
            own = memory.allocate(sizing.size.bytes)
            buffer = own
        }
        if (own.remaining() >= need) return own
        // Replies it held leave no room: the next buffer is bigger.
        sizing.pressure = true
        return null
    }

    /** The replies queued, ready to send, or null when there are none. */
    fun takeOwed(): PlatformBuffer? {
        // While the socket still has the last ones, the buffer is the socket's: its position is how far the send got.
        if (sending.load()) return null
        val own = buffer ?: return null
        if (own.position() == 0) return null
        lastUsed = own.position()
        own.resetForRead()
        sending.store(true)
        return own
    }

    /** The socket is done with what [takeOwed] gave: the queue starts again, and a [send] waiting for room goes on. */
    fun released() {
        val own = buffer ?: return
        own.resetForWrite()
        if (sizing.passed(lastUsed)) {
            // Empty and the socket's no more: made again at the new size on the next reply.
            own.freeIfNeeded()
            buffer = null
        }
        sending.store(false)
        if (waiter.load() != null) waiter.exchange(null)?.resume(Unit) { _, _, _ -> }
    }

    fun free() {
        buffer?.freeIfNeeded()
        buffer = null
    }

    companion object {
        private val BUSY: Outcome<Unit> = Outcome.failed(Busy(BusyKind.Queue))

        /** The most a reply is copied into the queue rather than written from where it is. */
        const val COPY_LIMIT = 4_096
    }
}
