package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.CoroutineContext

/** A channel that hands out a script: chunk `k` is the one byte `k + 1`, one chunk per read while any are [sent]. */
@OptIn(ExperimentalAtomicApi::class)
internal class ScriptedChannel : ChannelRead {
    private val sent = AtomicInt(0)
    private val taken = AtomicInt(0)

    private val asked = AtomicInt(0)
    private val over = AtomicInt(0)

    /** Chunks the channel handed out. */
    val handedOut: Int get() = taken.load()

    /** Times it was asked, whatever it answered: each is a system call on a socket. */
    val asks: Int get() = asked.load()

    /** The peer finished: the end is read after what was [sent]. */
    fun finish() = over.store(1)

    fun send(chunks: Int = 1) {
        sent.addAndFetch(chunks)
    }

    override fun read(into: PlatformBuffer): Int {
        asked.incrementAndFetch()
        while (true) {
            val next = taken.load()
            if (next >= sent.load()) return if (over.load() == 1) -1 else 0
            if (taken.compareAndSet(next, next + 1)) {
                into.writeByte((next + 1).toByte())
                return 1
            }
        }
    }
}

/** Buffers that count their frees: a chunk the seat frees is a chunk no reader got. */
@OptIn(ExperimentalAtomicApi::class)
internal class CountingChunks : ChunkSource {
    private val handedOutChunks = AtomicReference<List<Counted>>(emptyList())

    /** Every chunk the seat took, in order. */
    val given: List<Counted> get() = handedOutChunks.load()

    override fun take(): PlatformBuffer =
        Counted(BufferFactory.managed().allocate(8.bytes)).also { chunk ->
            while (true) {
                val before = handedOutChunks.load()
                if (handedOutChunks.compareAndSet(before, before + chunk)) break
            }
        }

    /** Chunks with bytes in them that the seat freed: lost, unless the socket closed. */
    fun freedWithBytes(): List<Int> = given.filter { it.freeCount > 0 && it.filled }.map { it.first }
}

@OptIn(InternalBufferApi::class, ExperimentalAtomicApi::class)
internal class Counted(
    private val inner: PlatformBuffer,
) : PlatformBuffer by inner,
    BufferWrapper {
    override fun wrapped(): PlatformBuffer = inner

    private val freed = AtomicInt(0)

    /** How many times the seat freed it. */
    val freeCount: Int get() = freed.load()

    /** Whether the channel put a chunk in it. */
    val filled: Boolean get() = inner[0].toInt() != 0

    /** The chunk's id, read without moving the buffer. */
    val first: Int get() = inner[0].toInt() - 1

    override fun freeNativeMemory() {
        freed.incrementAndFetch()
    }
}

/** Counts the seat's asks for read interest. */
@OptIn(ExperimentalAtomicApi::class)
internal class CountingArms : ReadInterest {
    private val armed = AtomicInt(0)

    /** How many times the seat asked. */
    val armCount: Int get() = armed.load()

    override fun armRead() {
        armed.incrementAndFetch()
    }
}

/** A dispatcher the test steps by hand: nothing it is handed runs until [runAll]. */
@OptIn(ExperimentalAtomicApi::class)
internal class SteppedDispatcher : CoroutineDispatcher() {
    private val queue = AtomicReference<List<Runnable>>(emptyList())

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        while (true) {
            val before = queue.load()
            if (queue.compareAndSet(before, before + block)) return
        }
    }

    fun runAll() {
        while (true) {
            val before = queue.load()
            val next = before.firstOrNull() ?: return
            if (queue.compareAndSet(before, before.drop(1))) next.run()
        }
    }
}

internal class EndOfStream : RuntimeException()
