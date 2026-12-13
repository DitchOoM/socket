package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlinx.coroutines.CoroutineDispatcher
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** A channel that hands out a script: chunk `k` is the one byte `k + 1`, one chunk per read while any are [sent]. */
internal class ScriptedChannel : ChannelRead {
    private val sent = AtomicInteger()
    private val taken = AtomicInteger()

    /** Chunks the channel handed out. */
    val handedOut: Int get() = taken.get()

    fun send(chunks: Int = 1) {
        sent.addAndGet(chunks)
    }

    override fun read(into: PlatformBuffer): Int {
        while (true) {
            val next = taken.get()
            if (next >= sent.get()) return 0
            if (taken.compareAndSet(next, next + 1)) {
                into.nioBytes().put((next + 1).toByte())
                return 1
            }
        }
    }
}

/** Buffers that count their frees: a chunk the seat frees is a chunk no reader got. */
internal class CountingChunks : ChunkSource {
    val given = ConcurrentLinkedQueue<Counted>()

    override fun take(): PlatformBuffer = Counted(BufferFactory.managed().allocate(8.bytes)).also { given += it }

    /** Chunks with bytes in them that the seat freed: lost, unless the socket closed. */
    fun freedWithBytes(): List<Int> = given.filter { it.frees.get() > 0 && it.filled }.map { it.first }
}

@OptIn(InternalBufferApi::class)
internal class Counted(
    private val inner: PlatformBuffer,
) : PlatformBuffer by inner,
    BufferWrapper {
    override fun wrapped(): PlatformBuffer = inner

    val frees = AtomicInteger()

    /** Whether the channel put a chunk in it. */
    val filled: Boolean get() = inner[0].toInt() != 0

    /** The chunk's id, read without moving the buffer. */
    val first: Int get() = inner[0].toInt() - 1

    override fun freeNativeMemory() {
        frees.incrementAndGet()
    }
}

/** Counts the seat's asks for read interest. */
internal class CountingArms : ReadInterest {
    val arms = AtomicInteger()

    override fun armRead() {
        arms.incrementAndGet()
    }
}

/** A dispatcher the test steps by hand: nothing it is handed runs until [runAll]. */
internal class SteppedDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        synchronized(queue) { queue.addLast(block) }
    }

    fun runAll() {
        while (true) {
            val next = synchronized(queue) { queue.removeFirstOrNull() } ?: return
            next.run()
        }
    }
}

internal class EndOfStream : RuntimeException()
