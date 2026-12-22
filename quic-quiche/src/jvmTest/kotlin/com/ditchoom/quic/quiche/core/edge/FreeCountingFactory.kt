package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * A factory over [inner] whose buffers count their frees and keep where they were allocated, by whom, and who freed them
 * first, so a test can hold an edge's memory to being freed exactly once, by its one owner, and a failure names each
 * buffer's allocation site and owner. Only buffers allocated from one of [sites] are kept.
 */
internal class FreeCountingFactory(
    private val inner: BufferFactory,
    private val sites: Set<Site> = setOf(Site.EdgeMemory),
    private val refusal: Refusal = Refusal.None,
) : BufferFactory {
    private val edge = ConcurrentLinkedQueue<CountedBuffer>()
    private val refusalSeen = AtomicInteger()

    /** Which allocation, if any, the factory refuses. */
    sealed interface Refusal {
        data object None : Refusal

        /** The [nth] allocation (from 1) from [site] throws [Refused]. */
        class At(
            val site: Site,
            val nth: Int,
            /** Throws an [OutOfMemoryError] (an Error, not an Exception) instead of [Refused]. */
            val fatal: Boolean = false,
        ) : Refusal
    }

    class Refused : RuntimeException("allocation refused")

    class RefusedFatally : OutOfMemoryError("allocation refused: direct buffer memory")

    /** The buffers allocated from one of [sites], so far. */
    fun edgeBuffers(): List<CountedBuffer> = edge.toList()

    /** Where a kept buffer was allocated: a frame of its allocation's stack. */
    enum class Site(
        val matches: (StackTraceElement) -> Boolean,
    ) {
        EdgeMemory({ it.className == "com.ditchoom.quic.quiche.core.edge.EdgeMemory" }),
        SockAddr({ it.methodName == "encodeToNative" }),
        AddressTokens({ it.className == "com.ditchoom.quic.quiche.core.demux.AddressTokens" }),

        /** What a connection's end reads its unread bytes through, and the copies its reads are lent. */
        EndHold({ it.className in END_HOLD }),

        /** The read buffer a stream's inbox takes when it is made (and the connection's idle one, when a stream gave it back). */
        IdleRead({ it.className == "com.ditchoom.quic.quiche.core.edge.IdleRead" }),

        /** The run a builder write (`write { }`) is made in, taken from the connection's memory by the chain it builds on. */
        Staged({ it.className == "com.ditchoom.buffer.pool.ChainedWriteBuffer" }),
        ConnectArgs({ it.methodName == "nullTerminated" || it.methodName == "connectionId" }),

        /** Any allocation the core makes. */
        Core({ it.className.startsWith(CORE) && !it.className.startsWith(TEST_FACTORY) }),
    }

    override val allocatesNativeMemory: Boolean get() = inner.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        val stack = Throwable().stackTrace
        when (refusal) {
            is Refusal.None -> Unit
            is Refusal.At ->
                if (stack.any(refusal.site.matches) && refusalSeen.incrementAndGet() == refusal.nth) {
                    throw if (refusal.fatal) RefusedFatally() else Refused()
                }
        }
        val made = inner.allocate(size, byteOrder)
        val site = sites.firstOrNull { stack.any(it.matches) } ?: return made
        return CountedBuffer(made, size, site, placeOf(stack), Party.of(stack), coreFrames(stack)).also { edge.add(it) }
    }

    /** The kept buffers not freed exactly once: never, or more than once. */
    fun notFreedOnce(): List<CountedBuffer> = edge.filter { it.frees.get() != 1 }

    /** The bytes of kept buffers not yet freed, as the inner factory sized them. */
    fun heldBytes(): Long = edge.filter { it.frees.get() == 0 }.sumOf { it.capacity.toLong() }

    /** [heldBytes] by the core frame that allocated each buffer, largest first. */
    fun heldByPlace(): Map<String, Long> =
        edge
            .filter { it.frees.get() == 0 }
            .groupBy { it.place }
            .mapValues { (_, buffers) -> buffers.sumOf { it.capacity.toLong() } }

    private fun placeOf(stack: Array<StackTraceElement>): String =
        stack
            .firstOrNull {
                it.className.startsWith(
                    CORE,
                ) &&
                    !it.className.startsWith(TEST_FACTORY) &&
                    !it.className.endsWith(".EdgeMemory")
            }?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            ?: "elsewhere"

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = inner.wrap(array, byteOrder)

    /** The edge buffers not freed once every setup handed to the lane has ended, its release included. */
    suspend fun unfreedOnceTheLaneEnded(): List<CountedBuffer> {
        OnSetupLane.handedEnded()
        return edge.filter { it.frees.get() == 0 }
    }

    /** Waits up to [bound] for every edge buffer to have been freed; returns those still not freed. */
    suspend fun unfreedAfter(bound: Duration): List<CountedBuffer> {
        val mark = TimeSource.Monotonic.markNow()
        while (mark.elapsedNow() < bound && edge.any { it.frees.get() == 0 }) delay(10.milliseconds)
        return edge.filter { it.frees.get() == 0 }
    }

    @OptIn(InternalBufferApi::class)
    class CountedBuffer(
        private val inner: PlatformBuffer,
        /** What was asked for; a pool may give more. */
        val asked: ByteCount,
        val site: Site,
        /** The core frame that allocated it. */
        val place: String,
        /** Who allocated it: the setup lane, a loop, or another thread. */
        val owner: Party,
        /** The core frames of its allocation, innermost first. */
        val allocatedAt: List<String>,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = inner

        val frees = AtomicInteger()
        val firstFreedOn = AtomicReference<Thread>()
        private val firstFree = AtomicReference<FirstFree>(FirstFree.NotYet)

        override fun freeNativeMemory() {
            val stack = Throwable().stackTrace
            firstFreedOn.compareAndSet(null, Thread.currentThread())
            firstFree.compareAndSet(FirstFree.NotYet, FirstFree.By(Party.of(stack)))
            frees.incrementAndGet()
            inner.freeNativeMemory()
        }

        /** Its size and site, how often it was freed and by whom first, and where and by whom it was allocated. */
        override fun toString(): String {
            val freed =
                when (val first = firstFree.get()) {
                    is FirstFree.NotYet -> "never freed"
                    is FirstFree.By -> "freed ${frees.get()}x, first by ${first.party}"
                }
            return "$site buffer of ${inner.capacity} B allocated at $place by $owner, $freed; allocated through " +
                allocatedAt.joinToString(" <- ")
        }
    }

    /** Whether a buffer was freed, and by whom first. */
    sealed interface FirstFree {
        data object NotYet : FirstFree

        class By(
            val party: Party,
        ) : FirstFree
    }

    /** Who ran an allocation or a free, from its stack and thread. */
    sealed interface Party {
        val thread: String

        /** A block the setup lane ran: a connect's or a serve's setup, or its release. */
        class SetupLane(
            override val thread: String,
            val block: String,
        ) : Party {
            override fun toString(): String = "the setup lane ($block, on $thread)"
        }

        /** A loop thread, running a connection's or a server's work. */
        class Loop(
            override val thread: String,
        ) : Party {
            override fun toString(): String = "loop thread $thread"
        }

        /** Any other thread: a caller's, or a test's. */
        class Other(
            override val thread: String,
            val outermost: String,
        ) : Party {
            override fun toString(): String = "thread $thread (in $outermost)"
        }

        companion object {
            fun of(stack: Array<StackTraceElement>): Party {
                val thread = Thread.currentThread().name
                val core = stack.filter { it.className.startsWith(CORE) && !it.className.startsWith(TEST_FACTORY) }
                val laneBlock = core.firstOrNull { "OnLane" in it.methodName || "OnLane" in it.className }
                val onLane = core.any { it.className.startsWith(LANE_HAND) || it.className.startsWith(SETUP_LANE) }
                return when {
                    laneBlock != null -> SetupLane(thread, laneBlock.frame())
                    onLane -> SetupLane(thread, core.first().frame())
                    core.any { it.className.startsWith(LOOP_PACKAGE) } -> Loop(thread)
                    else -> Other(thread, (core.lastOrNull() ?: stack.last()).frame())
                }
            }
        }
    }
}

private fun StackTraceElement.frame(): String = "${className.substringAfterLast('.')}.$methodName:$lineNumber"

/** The frames of [stack] in the core, but the factory's own, innermost first. */
private fun coreFrames(stack: Array<StackTraceElement>): List<String> =
    stack.filter { it.className.startsWith(CORE) && !it.className.startsWith(TEST_FACTORY) }.map { it.frame() }

private const val CORE = "com.ditchoom.quic.quiche.core."
private val END_HOLD = setOf("${CORE}conn.EndHold", "${CORE}conn.Rested")
private const val TEST_FACTORY = "com.ditchoom.quic.quiche.core.edge.FreeCountingFactory"
private const val LANE_HAND = "com.ditchoom.quic.quiche.core.edge.LaneHand"
private const val SETUP_LANE = "com.ditchoom.quic.quiche.core.edge.OnSetupLane"
private const val LOOP_PACKAGE = "com.ditchoom.quic.quiche.core.loop."
