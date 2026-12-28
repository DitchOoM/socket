package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.freeIfNeeded
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Whether the calling thread is the connection's own, inside the pass it is in now. Any thread asks; only that one is told yes. */
internal fun interface PassCheck {
    fun inPass(): Boolean
}

/** What came of a reply offered to [ReplyTurns]. */
internal enum class Queueing {
    Queued,

    /** The replies queued leave no room: they have to go out first. */
    Full,

    /** Somebody else has the buffer now (the pass, another reply, the socket): [ReplyTurns.awaitTurn]. */
    Taken,

    /** The connection's replies are over. */
    Over,
}

/**
 * The one owner of the question who may touch a connection's queued replies. Their buffer is private here, and every way to it goes
 * through [word], so a thread whose turn it is not never reaches the buffer: it is told [Queueing.Taken], and may wait.
 *
 * - [IDLE], [OWED]: nobody has it; nothing is queued, or something is.
 * - [PASS]: the connection's thread, from the first reply of a pass until it sends them. Further replies of the pass cost one look at the word.
 * - [TURN]: one reply of any other thread, while it is written into the buffer.
 * - [SOCKET]: the bytes are going out ([takeOwed], [takeAll]) until [released].
 *
 * [OVER] beside any of them: the connection's replies ended ([end]). Who has the buffer then gives its memory back as it leaves; nobody
 * takes it any more.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ReplyTurns(
    private val memory: BufferFactory,
    cap: Int,
    private val pass: PassCheck,
) {
    private val word = AtomicInt(IDLE)
    private val waiters = AtomicReference<Waiting>(Waiting.Nobody)

    // Below: only by who has the word.
    private val sizing = ReplySizing(cap)
    private var buffer: PlatformBuffer? = null

    /** How many bytes [takeOwed] or [takeAll] gave out. */
    private var out = 0
    private var filling = Filling.Between

    /** Whether a reply is being written into the buffer: what writes it may ask for another one from inside. */
    private enum class Filling { Between, Reply }

    /** The bytes the buffer can hold now: what a test of the adaptive size reads. */
    val bufferBytes: Int get() = buffer?.capacity ?: 0

    /** Whether nothing is queued and nobody has the buffer. */
    val isIdle: Boolean get() = word.load().let { it == IDLE || it == OVER }

    /** Whether the connection's replies are over: none is taken any more. */
    val isOver: Boolean get() = word.load() and OVER != 0

    /** Whether somebody has the buffer now: the pass, a reply, or the socket. */
    val isTaken: Boolean get() = word.load() and OVER.inv() > OWED

    /** Queues all of [bytes], [size] of them, or nothing. */
    fun copy(
        bytes: ReadBuffer,
        size: Int,
    ): Queueing = queued(size) { it.write(bytes, bytes.position(), size) }

    /** Queues [value], at most [max] bytes as [encoder] writes it, or nothing. */
    fun <V> encode(
        value: V,
        encoder: Encoder<V>,
        max: Int,
    ): Queueing = queued(max) { encoder.encode(it, value, EncodeContext.Empty) }

    /** Queues what [write] writes, at most [max] bytes, or nothing. */
    fun lend(
        max: Int,
        write: (WriteBuffer) -> Unit,
    ): Queueing =
        queued(max) { room ->
            val limit = room.limit()
            room.setLimit(room.position() + max)
            try {
                write(room)
            } finally {
                room.setLimit(limit)
            }
        }

    /** Lends the buffer to [write] once it has room for [need] more bytes; what a throwing [write] wrote is dropped. */
    private inline fun queued(
        need: Int,
        write: (PlatformBuffer) -> Unit,
    ): Queueing {
        if (!take()) return if (word.load() and OVER != 0) Queueing.Over else Queueing.Taken
        try {
            val room = roomFor(need) ?: return Queueing.Full
            var end = room.position()
            filling = Filling.Reply
            try {
                write(room)
                end = room.position()
            } finally {
                filling = Filling.Between
                room.position(end)
            }
            return Queueing.Queued
        } finally {
            // The pass keeps it until it sends.
            if (word.load() != PASS) leave(standing())
        }
    }

    /** Whether the caller has the buffer now. */
    private fun take(): Boolean {
        while (true) {
            val seen = word.load()
            if (seen == PASS) return pass.inPass() && filling == Filling.Between
            if (seen != IDLE && seen != OWED) return false
            if (word.compareAndSet(seen, if (pass.inPass()) PASS else TURN)) return true
        }
    }

    private fun standing(): Int = if (queuedBytes() > 0) OWED else IDLE

    private fun queuedBytes(): Int = buffer?.position() ?: 0

    /** Who had the buffer leaves it as [next]; after the end its memory goes back instead. Who waits looks again. */
    private fun leave(next: Int) {
        while (true) {
            val seen = word.load()
            if (seen and OVER != 0) {
                giveBack()
                word.store(OVER)
                break
            }
            if (word.compareAndSet(seen, next)) break
        }
        if (waiters.load() !== Waiting.Nobody) wakeAll()
    }

    private fun giveBack() {
        val own = buffer ?: return
        buffer = null
        own.freeIfNeeded()
    }

    /**
     * The buffer to write [need] more bytes into, or null when what is queued leaves no room. One that holds nothing and is too small for
     * [need] is made again, bigger.
     */
    private fun roomFor(need: Int): PlatformBuffer? {
        val had = buffer
        if (had != null && (had.position() > 0 || had.remaining() >= need)) {
            if (had.remaining() >= need) return had
            // Replies it held leave no room: the next buffer is bigger.
            sizing.pressure = true
            return null
        }
        giveBack()
        sizing.fit(need)
        return memory.allocate(sizing.size.bytes).also { buffer = it }
    }

    /** Whether there are replies queued and nobody else has them: then [owed] is the socket's until [released]. */
    fun takeOwed(): Boolean {
        while (true) {
            when (word.load()) {
                PASS -> {
                    if (!pass.inPass()) return false
                    if (queuedBytes() == 0) {
                        leave(IDLE)
                        return false
                    }
                    // Not when it ended since the look: then the pass leaves, below.
                    if (!word.compareAndSet(PASS, SOCKET)) continue
                    flip()
                    return true
                }
                OWED ->
                    if (word.compareAndSet(OWED, SOCKET)) {
                        flip()
                        return true
                    }
                PASS or OVER -> {
                    // It ended during the pass: the pass leaves now, and the memory goes back.
                    if (pass.inPass()) leave(IDLE)
                    return false
                }
                else -> return false
            }
        }
    }

    /** [takeOwed], once a reply that is just being written is in. */
    suspend fun takeOwedAfterTurn(): Boolean {
        while (true) {
            if (takeOwed()) return true
            if (word.load() and OVER.inv() != TURN) return false
            awaitTurn()
        }
    }

    /** Only by who [takeOwed] answered true: the replies, ready to be sent. */
    fun owed(): PlatformBuffer = buffer ?: throw NothingTaken()

    /**
     * Takes the buffer for a write behind what is queued, also when nothing is ([taken] says): nothing is queued until [released]. False while
     * somebody else has it.
     */
    fun takeAll(): Boolean {
        while (true) {
            val seen = word.load()
            val mine = if (seen == PASS) pass.inPass() else seen == IDLE || seen == OWED
            if (!mine) return false
            if (word.compareAndSet(seen, SOCKET)) {
                flip()
                return true
            }
        }
    }

    /** Only by who [takeAll] answered true: the replies queued before, or null when there were none. */
    fun taken(): PlatformBuffer? = if (out > 0) buffer else null

    /** What is queued, if anything, is ready to be read. */
    private fun flip() {
        out = queuedBytes()
        if (out > 0) buffer?.resetForRead()
    }

    /** The socket reads nothing of what [takeOwed] or [takeAll] gave any more: the queue starts again. */
    fun released() {
        val used = out
        out = 0
        if (used > 0) {
            buffer?.resetForWrite()
            // At the new size on the next reply.
            if (sizing.passed(used)) giveBack()
        }
        leave(IDLE)
    }

    /** No reply is taken from here on. The buffer's memory goes back now, or as who has it leaves it. */
    fun end() {
        while (true) {
            val seen = word.load()
            if (seen and OVER != 0) return
            if (!word.compareAndSet(seen, seen or OVER)) continue
            if (seen <= OWED) leave(OVER)
            return
        }
    }

    /** Who waits for the buffer to be left, the latest first. */
    private sealed interface Waiting {
        /** How many are held, some that gave up among them. */
        val held: Int

        /** At how many held it is looked through ([pruned]). */
        val prunedAt: Int

        data object Nobody : Waiting {
            override val held: Int get() = 0
            override val prunedAt: Int get() = PRUNED_AT_LEAST_AT
        }

        class One(
            val who: CancellableContinuation<Unit>,
            val others: Waiting,
            override val prunedAt: Int = others.prunedAt,
        ) : Waiting {
            override val held: Int = others.held + 1
        }
    }

    /**
     * [all], without those that gave up once it is twice as long as it was after the last look through it: what is held follows how many wait,
     * not how many gave up, and a wait costs few steps on average.
     */
    private fun pruned(all: Waiting): Waiting {
        if (all.held < all.prunedAt) return all
        val waiting = ArrayList<CancellableContinuation<Unit>>()
        var at = all
        while (at is Waiting.One) {
            if (at.who.isActive) waiting += at.who
            at = at.others
        }
        val next = maxOf(PRUNED_AT_LEAST_AT, 2 * waiting.size)
        return waiting.foldRight<_, Waiting>(Waiting.Nobody) { who, others -> Waiting.One(who, others, next) }
    }

    /** Returns once nobody has the buffer; somebody may have taken it again by then. */
    suspend fun awaitTurn() {
        if (!isTaken) return
        suspendCancellableCoroutine { who ->
            while (true) {
                val others = waiters.load()
                if (waiters.compareAndSet(others, Waiting.One(who, pruned(others)))) break
            }
            // It may have been left between the check and the store.
            if (!isTaken) wakeAll()
        }
    }

    private fun wakeAll() {
        var waiting = waiters.exchange(Waiting.Nobody)
        while (waiting is Waiting.One) {
            waiting.who.resume(Unit) { _, _, _ -> }
            waiting = waiting.others
        }
    }

    /** How many waiters are held, some that gave up among them: what a test of their number reads. */
    internal val waitersHeld: Int get() = waiters.load().held

    private companion object {
        const val IDLE = 0
        const val OWED = 1
        const val PASS = 2
        const val TURN = 3
        const val SOCKET = 4
        const val OVER = 8

        /** Fewer waiters than this are not looked through for those that gave up. */
        const val PRUNED_AT_LEAST_AT = 16
    }
}

/** The replies were asked for by somebody who had not taken them. */
internal class NothingTaken : IllegalStateException()
