@file:OptIn(ExperimentalAtomicApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.NativeMemoryAccess
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.leaseSlotCount
import com.ditchoom.io.openLeaseCount
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A factory over native memory that counts buffers by what they are for, and counts their frees, so what a connection
 * still holds while it is open can be told from what its close frees: [LentBytes.ROOM] is a stream's read buffer,
 * what the send queues make through [chunks] is a send-queue chunk, whatever its size (a read of a stream's first size is as
 * large as its first chunk, so size cannot tell them), anything else is other. A pool's own statistics cannot say this,
 * since a buffer too big to pool is never counted back in.
 */
internal class OpenLiveFactory : PurposeFactory {
    private val made = Array(KINDS) { AtomicInt(0) }
    private val freed = Array(KINDS) { AtomicInt(0) }

    /** Buffers made that nobody has freed. */
    fun live(kind: OpenBufferKind): Int = made[kind.ordinal].load() - freed[kind.ordinal].load()

    private val sizes = AtomicReference<Map<Int, Int>>(emptyMap())

    /** The sizes of the live buffers of [OpenBufferKind.Other], with how many of each: what a failure names. */
    fun otherSizes(): Map<Int, Int> = sizes.load().filterValues { it != 0 }

    private fun sized(
        size: Int,
        by: Int,
    ) {
        while (true) {
            val now = sizes.load()
            if (sizes.compareAndSet(now, now + (size to (now[size] ?: 0) + by))) return
        }
    }

    /** Buffers ever made. */
    fun made(kind: OpenBufferKind): Int = made[kind.ordinal].load()

    override val allocatesNativeMemory: Boolean get() = BufferPool.io.allocatesNativeMemory

    /** Every buffer the connection's send queues make, whatever its size: a read of the same size is not one. */
    override val chunks: BufferFactory =
        object : BufferFactory by this {
            override fun allocate(
                size: ByteCount,
                byteOrder: ByteOrder,
            ): PlatformBuffer = create(OpenBufferKind.Chunk, size, byteOrder)
        }

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = create(kindOf(size.toIntClamped()), size, byteOrder)

    private fun create(
        kind: OpenBufferKind,
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        made[kind.ordinal].fetchAndAdd(1)
        if (kind == OpenBufferKind.Other) sized(size.toIntClamped(), 1)
        return OpenKindCountedBuffer(BufferPool.io.allocate(size, byteOrder)) {
            freed[kind.ordinal].fetchAndAdd(1)
            if (kind == OpenBufferKind.Other) sized(size.toIntClamped(), -1)
        }
    }

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = BufferPool.io.wrap(array, byteOrder)

    private companion object {
        val KINDS = OpenBufferKind.entries.size

        fun kindOf(size: Int): OpenBufferKind =
            when (size) {
                LentBytes.ROOM -> OpenBufferKind.Read
                else -> if (DatagramClass.entries.any { it.bytes == size }) OpenBufferKind.Datagram else OpenBufferKind.Other
            }
    }
}

/** What a buffer of a [OpenLiveFactory] is for, told by its size. */
internal enum class OpenBufferKind { Read, Chunk, Datagram, Other }

/** A buffer that reports its first free to [onFree] and hands its memory address on, so quiche can use it in place. */
@OptIn(InternalBufferApi::class)
private class OpenKindCountedBuffer(
    private val inner: PlatformBuffer,
    private val onFree: () -> Unit,
) : PlatformBuffer by inner,
    NativeMemoryAccess,
    BufferWrapper {
    override fun wrapped(): PlatformBuffer = inner

    private val released = AtomicInt(0)

    override val nativeAddress: Long get() = inner.nativeMemoryAccess!!.nativeAddress
    override val nativeSize: Long get() = inner.nativeMemoryAccess!!.nativeSize

    override fun freeNativeMemory() {
        if (released.compareAndSet(0, 1)) {
            onFree()
            inner.freeNativeMemory()
        }
    }
}

/**
 * What one end of an open connection holds for its streams, read at one moment: inside the connection (its stream table,
 * parked readers, reads handed their caller's bytes) and outside it (buffers its factory made and nobody freed).
 */
internal class OpenHeld(
    val streams: Int,
    val parked: Int,
    /** Reads whose caller still has the bytes it was handed. */
    val handed: Int,
    /** Reads the connection lists as handed bytes, those taken since among them: how many stay says how the last streams overlapped. */
    val listed: Int,
    val reads: Int,
    val chunks: Int,
    /**
     * Buffers of a datagram's size: the loop's own, with a slot more each time every earlier one held a datagram that came while
     * a caller was inside, which the loop keeps ([LoopMemory.COPY_CAP] at most). A slow host makes hundreds.
     */
    val datagrams: Int,
    val other: Int,
    /** [other]'s sizes, with how many of each. */
    val otherSizes: Map<Int, Int>,
    /** The plain-form streams the public connection lists, or -1 for an end that has none. */
    val plain: Int,
    /** Each stream the table still has, with where each direction stands. */
    val entries: List<String>,
    /** Where the end's handlers stand: its lanes, the pool's threads and what waits for them. */
    val handlers: String,
) {
    override fun toString(): String =
        "streams=$streams parked=$parked handed=$handed listed=$listed readBuffers=$reads sendChunks=$chunks " +
            "datagramBuffers=$datagrams otherBuffers=$other$otherSizes plain=$plain" +
            if (entries.isEmpty()) "" else "\n      " + entries.joinToString("\n      ") + "\n    handlers: " + handlers
}

/** What the process holds in its lease table, which every connection in it shares. */
internal class OpenLeased(
    val open: Int,
    val slots: Int,
) {
    override fun toString(): String = "openLeases=$open leaseSlots=$slots"

    companion object {
        fun now() = OpenLeased(openLeaseCount(), leaseSlotCount())
    }
}

/** What an end's stream table holds, answered from inside the connection. */
private class OpenHeldProbe(
    private val core: CoreConnection,
    private val factory: OpenLiveFactory,
    private val plain: Int,
) : ConnWork() {
    val answer = CompletableDeferred<OpenHeld?>()

    override fun run(inside: Inside) {
        val entries = ArrayList<String>()
        inside.streams.forEachEntry { entry ->
            if (entries.size < SHOWN) {
                entries +=
                    "stream ${entry.id.id}: received=${entry.received::class.simpleName} sent=${entry.sent::class.simpleName} " +
                    "reader=${entry.reader::class.simpleName} writer=${entry.writer::class.simpleName}"
            }
        }
        answer.complete(
            OpenHeld(
                streams = inside.streams.liveStreams(),
                parked = inside.streams.reads.waiting,
                handed = core.edge.handed.inHand(),
                listed = core.edge.handed.held(),
                reads = factory.live(OpenBufferKind.Read),
                chunks = factory.live(OpenBufferKind.Chunk),
                datagrams = factory.live(OpenBufferKind.Datagram),
                other = factory.live(OpenBufferKind.Other),
                otherSizes = factory.otherSizes(),
                plain = plain,
                entries = entries,
                handlers = core.handlers.described(),
            ),
        )
    }

    override fun gone(end: ConnEnd) {
        answer.complete(null)
    }

    private companion object {
        const val SHOWN = 12
    }
}

/**
 * What this open connection holds now, read inside it on its loop; null once it has ended. [plain] is the public
 * connection's count of plain-form streams it lists, or -1.
 */
internal suspend fun CoreConnection.heldBy(
    factory: OpenLiveFactory,
    plain: Int = -1,
): OpenHeld? {
    val probe = OpenHeldProbe(this, factory, plain)
    submit(probe, CallerPlace.HandToLoop)
    return withTimeout(PROBE_WAIT) { probe.answer.await() }
}

private val PROBE_WAIT = 10.seconds

/**
 * How the counts that must stay fixed compare between two moments of one run. [OpenHeld.plain] is not among them: that list is
 * pruned when the next stream is made, so it rises and falls with the streams in flight, and its bound is the level's.
 */
internal fun OpenHeld.grewFrom(earlier: OpenHeld): String? {
    val grown = ArrayList<String>()
    if (streams > earlier.streams) grown += "streams $streams > ${earlier.streams}"
    if (parked > earlier.parked) grown += "parked $parked > ${earlier.parked}"
    if (reads > earlier.reads) grown += "readBuffers $reads > ${earlier.reads}"
    if (chunks > earlier.chunks) grown += "sendChunks $chunks > ${earlier.chunks}"
    // Buffers of no stream (a path probe, a token) come and go by one or two; a leak per stream is a thousand.
    if (other > earlier.other + 2) grown += "otherBuffers $other > ${earlier.other} + 2"
    return if (grown.isEmpty()) null else grown.joinToString(", ")
}

/** Polls [condition] every few milliseconds until it holds or [within] passes, on the wall clock; whether it held. */
internal suspend fun waitFor(
    within: Duration,
    condition: suspend () -> Boolean,
): Boolean {
    val since = TimeSource.Monotonic.markNow()
    while (!condition()) {
        if (since.elapsedNow() >= within) return false
        delay(POLL)
    }
    return true
}

private val POLL = 5.milliseconds
