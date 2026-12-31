@file:OptIn(InternalBufferApi::class)
@file:MustUseReturnValues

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
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TooLarge
import com.ditchoom.outcome.TrySendFailed
import com.ditchoom.transport.InternalSocketApi

/**
 * Where a frame handler replies. A reply is queued and goes out when the pass that made it ends, in one send for all of them.
 *
 * Every [send] returns [Unit] and never fails: a reply that finds no room waits until the socket took what is queued (the peer
 * is behind, and the connection stops reading meanwhile), and a reply too big for the connection's reply buffer leaves from
 * memory of its own. A handler whose last call is a [send] is a tail call: it costs nothing when there is room.
 *
 * It may be called from any thread and any dispatcher until the handler returns: a [send] waits for its turn, a [trySend] that comes
 * while another thread has the queue is [Busy]. Replies made one after another leave in that order.
 *
 * The queue's buffer is the connection's own: it starts small, grows to what the replies need and shrinks again when they no
 * longer do, from the buffer factory the connection was given, never past the cap set in `receiveFrames`.
 */
@SubclassOptInRequired(InternalSocketApi::class)
interface TcpReply {
    /**
     * Queues all of [bytes] (read in place, never moved) or none: [Busy] ([BusyKind.Queue]) when the replies queued in this
     * pass or still going out leave no room for them, also while another thread has the queue; [TooLarge] for bytes that no queue
     * takes whole; [End.WeFinished] once the connection's replies are over. Never suspends.
     */
    fun trySend(bytes: ReadBuffer): Outcome<Unit, TrySendFailed>

    /**
     * Encodes [value] with [encoder] into the queue, all of it or none, with the answers of [trySend] of its bytes. The
     * encoder must state a size ([Encoder.wireSize] with a maximum): a value of unknown size is [TooLarge].
     */
    fun <V> trySend(
        value: V,
        encoder: Encoder<V>,
    ): Outcome<Unit, TrySendFailed>

    /**
     * Lends the queue's buffer to [write], which writes at most [maxBytes] into it: nothing is copied. All of it or none
     * ([Busy], [TooLarge] as for [trySend] of that many bytes). Never suspends.
     */
    fun trySend(
        maxBytes: ByteCount,
        write: (WriteBuffer) -> Unit,
    ): Outcome<Unit, TrySendFailed>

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
internal interface ReplyRoute : PassCheck {
    /** Has what is queued sent: from the pass at once, from anywhere else by the feed's own coroutine, so a caller that gives up takes nothing with it. */
    fun sendQueued()

    /** Writes [queued] (when there is any), then all of [bytes], and returns once the socket took them. */
    suspend fun writeLarge(
        queued: PlatformBuffer?,
        bytes: ReadBuffer,
    )

    object None : ReplyRoute {
        override fun inPass(): Boolean = false

        override fun sendQueued() {}

        override suspend fun writeLarge(
            queued: PlatformBuffer?,
            bytes: ReadBuffer,
        ) {}
    }
}

/** How big the reply buffer is: its size follows the replies, within [cap]. */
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
 * A connection's replies, packed into one buffer made from the injected factory the first time one is queued and sized by what the
 * replies need. A handler may reply from any thread: [turns] alone says who may touch the buffer, and has it. A reply that finds it taken
 * waits for its turn, or is refused as [Busy] when it cannot wait.
 */
internal class ReplyQueue(
    private val memory: BufferFactory,
    private val cap: Int,
    /** The most a reply is copied into the queue: above it, the reply is written from where it is. */
    private val copyLimit: Int = minOf(COPY_LIMIT, cap),
    private val route: ReplyRoute = ReplyRoute.None,
) : TcpReply {
    val turns = ReplyTurns(memory, cap, route)

    override fun trySend(bytes: ReadBuffer): Outcome<Unit, TrySendFailed> {
        val size = bytes.remaining()
        if (size > cap) return Outcome.failed(TooLarge(size.toLong(), cap.toLong()))
        return answer(turns.copy(bytes, size))
    }

    override fun <V> trySend(
        value: V,
        encoder: Encoder<V>,
    ): Outcome<Unit, TrySendFailed> {
        val max = maxOf(value, encoder)
        if (max < 0 || max > cap) return tooLarge(value, encoder, max)
        return answer(turns.encode(value, encoder, max.toInt()))
    }

    override fun trySend(
        maxBytes: ByteCount,
        write: (WriteBuffer) -> Unit,
    ): Outcome<Unit, TrySendFailed> {
        val max = maxBytes.inWholeBytes
        if (max > cap) return Outcome.failed(TooLarge(max, cap.toLong()))
        return answer(turns.lend(max.toInt(), write))
    }

    private fun answer(came: Queueing): Outcome<Unit, TrySendFailed> =
        when (came) {
            Queueing.Queued -> Outcome.Ok
            Queueing.Full, Queueing.Taken -> BUSY
            Queueing.Over -> OVER
        }

    // The sends call another suspend function only in tail position: no state machine, nothing allocated when there is room.
    override suspend fun send(bytes: ReadBuffer) {
        val size = bytes.remaining()
        if (size > copyLimit) return sendLarge(bytes, null)
        val came = turns.copy(bytes, size)
        if (came != Queueing.Queued) return sendWhenRoom(bytes, size, came)
    }

    override suspend fun <V> send(
        value: V,
        encoder: Encoder<V>,
    ) {
        val max = maxOf(value, encoder)
        if (max < 0 || max > cap) return sendEncodedOnItsOwn(value, encoder)
        val came = turns.encode(value, encoder, max.toInt())
        if (came != Queueing.Queued) return sendWhenRoom(value, encoder, max.toInt(), came)
    }

    override suspend fun send(
        maxBytes: ByteCount,
        write: (WriteBuffer) -> Unit,
    ) {
        val max = maxBytes.inWholeBytes
        if (max > cap) return sendWrittenOnItsOwn(max, write)
        val came = turns.lend(max.toInt(), write)
        if (came != Queueing.Queued) return sendWhenRoom(max.toInt(), write, came)
    }

    private suspend fun sendWhenRoom(
        bytes: ReadBuffer,
        size: Int,
        first: Queueing,
    ) {
        var came = first
        while (mayTryAgain(came)) came = turns.copy(bytes, size)
    }

    private suspend fun <V> sendWhenRoom(
        value: V,
        encoder: Encoder<V>,
        max: Int,
        first: Queueing,
    ) {
        var came = first
        while (mayTryAgain(came)) came = turns.encode(value, encoder, max)
    }

    private suspend fun sendWhenRoom(
        max: Int,
        write: (WriteBuffer) -> Unit,
        first: Queueing,
    ) {
        var came = first
        while (mayTryAgain(came)) came = turns.lend(max, write)
    }

    /** Waits for what a reply that [came] to this lacks. False when there is nothing to wait for: it is queued, or the connection is over. */
    private suspend fun mayTryAgain(came: Queueing): Boolean {
        when (came) {
            Queueing.Queued, Queueing.Over -> return false
            Queueing.Full -> route.sendQueued()
            Queueing.Taken -> turns.awaitTurn()
        }
        return true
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
     * Writes [bytes] from where they are, behind what is queued and in one gather with it, and returns once the socket took them. What the
     * socket still has of the queue goes first: nothing overtakes it. [owned] is freed once nothing reads it any more.
     */
    private suspend fun sendLarge(
        bytes: ReadBuffer,
        owned: PlatformBuffer?,
    ) {
        try {
            while (!turns.takeAll()) {
                if (turns.isOver) return
                turns.awaitTurn()
            }
            try {
                route.writeLarge(turns.taken(), bytes)
            } finally {
                turns.released()
            }
        } finally {
            owned?.freeIfNeeded()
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
    ): Outcome<Unit, TrySendFailed> = Outcome.failed(TooLarge(leastOf(value, encoder, max), cap.toLong()))

    private companion object {
        val BUSY: Outcome<Unit, TrySendFailed> = Outcome.failed(Busy(BusyKind.Queue))
        val OVER: Outcome<Unit, TrySendFailed> = Outcome.failed(End.WeFinished)

        /** The most a reply is copied into the queue rather than written from where it is. */
        const val COPY_LIMIT = 4_096
    }
}
