@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.socket.benchmark

import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OrderedRing
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Settlement
import kotlinx.coroutines.channels.Channel
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OperationsPerInvocation
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.random.Random

private const val MESSAGES = 4096

/** Spins briefly, then yields: past the core count a spinning waiter would hold the core its producer needs. */
private fun pause(spins: Int) {
    if (spins < 64) Thread.onSpinWait() else Thread.yield()
}

/** One way to keep acks in arrival order while handlers finish out of order. The lane reserves and retires. */
private interface Reorder {
    fun tryReserve(payload: Long): Boolean

    /** Any thread: the handler of the [n]th reserved message finished. */
    fun settle(n: Long)

    /** Lane: emits the contiguous finished run; returns how many. */
    fun retire(): Int

    var acks: Long
}

private class RingReorder(
    capacity: Int,
) : Reorder {
    private val ring = OrderedRing(capacity, LaneWake { })
    override var acks = 0L

    override fun tryReserve(payload: Long): Boolean = ring.reserve(payload, Nanos(0), { false }) { true }

    override fun settle(n: Long) {
        ring.settle(Seq(n), Settlement.Done)
    }

    override fun retire(): Int = ring.retire { payload, _ -> acks += payload }
}

/** The ring's algorithm behind one lock: settle marks under it, retire drains under it. */
private class LockedReorder(
    private val capacity: Int,
) : Reorder {
    private val lock = ReentrantLock()
    private val size = Integer.highestOneBit(capacity - 1).coerceAtLeast(1) shl 1
    private val done = BooleanArray(size)
    private val payloads = LongArray(size)
    private var head = 0L
    private var next = 0L
    override var acks = 0L

    override fun tryReserve(payload: Long): Boolean {
        if (next - head == capacity.toLong()) return false
        payloads[(next and (size - 1).toLong()).toInt()] = payload
        next++
        return true
    }

    override fun settle(n: Long) {
        lock.withLock { done[(n and (size - 1).toLong()).toInt()] = true }
    }

    override fun retire(): Int {
        var k = 0
        lock.withLock {
            while (head < next) {
                val i = (head and (size - 1).toLong()).toInt()
                if (!done[i]) break
                done[i] = false
                acks += payloads[i]
                head++
                k++
            }
        }
        return k
    }
}

/** Handlers send their number to one channel; the lane receives, marks a reorder buffer, and drains it. */
private class ChannelReorder(
    private val capacity: Int,
) : Reorder {
    private val channel = Channel<Long>(Channel.UNLIMITED)
    private val size = Integer.highestOneBit(capacity - 1).coerceAtLeast(1) shl 1
    private val done = BooleanArray(size)
    private val payloads = LongArray(size)
    private var head = 0L
    private var next = 0L
    override var acks = 0L

    override fun tryReserve(payload: Long): Boolean {
        if (next - head == capacity.toLong()) return false
        payloads[(next and (size - 1).toLong()).toInt()] = payload
        next++
        return true
    }

    override fun settle(n: Long) {
        channel.trySend(n)
    }

    override fun retire(): Int {
        while (true) {
            val n = channel.tryReceive().getOrNull() ?: break
            done[(n and (size - 1).toLong()).toInt()] = true
        }
        var k = 0
        while (head < next) {
            val i = (head and (size - 1).toLong()).toInt()
            if (!done[i]) break
            done[i] = false
            acks += payloads[i]
            head++
            k++
        }
        return k
    }
}

/**
 * Ordered completion across threads: the lane (the benchmark thread) reserves [MESSAGES] messages as room allows and
 * retires; [completers] threads settle them in [order] (within windows of `min(capacity, MESSAGES)`, so the window
 * can always fill). Time and allocation are per message. Waiters spin briefly, then yield.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@OperationsPerInvocation(MESSAGES)
open class OrderedCompletion {
    @Param("ring", "lock", "channel")
    lateinit var impl: String

    @Param("1", "8", "64")
    var completers = 0

    @Param("inOrder", "reverse", "random")
    lateinit var order: String

    @Param("16", "65535")
    var capacity = 0

    private lateinit var reorder: Reorder
    private lateinit var settleOrder: IntArray
    private val round = AtomicLong()
    private val reserved = AtomicLong()

    @Volatile private var base = 0L

    @Volatile private var running = true
    private var total = 0L
    private var retireCalls = 0L
    private var retiringCalls = 0L
    private val workers = ArrayList<Thread>()

    @Setup(Level.Trial)
    fun setUp() {
        reorder =
            when (impl) {
                "ring" -> RingReorder(capacity)
                "lock" -> LockedReorder(capacity)
                else -> ChannelReorder(capacity)
            }
        val window = minOf(capacity, MESSAGES)
        val random = Random(7)
        settleOrder =
            IntArray(MESSAGES).also { perm ->
                for (start in 0 until MESSAGES step window) {
                    val end = minOf(start + window, MESSAGES)
                    val chunk = (start until end).toMutableList()
                    when (order) {
                        "reverse" -> chunk.reverse()
                        "random" -> chunk.shuffle(random)
                    }
                    chunk.forEachIndexed { k, p -> perm[start + k] = p }
                }
            }
        running = true
        repeat(completers) { w -> workers += Thread({ complete(w) }, "completer-$w").apply { isDaemon = true }.also { it.start() } }
    }

    private fun complete(w: Int) {
        var seen = 0L
        var idle = 0
        while (running) {
            val r = round.get()
            if (r == seen) {
                pause(idle++)
                continue
            }
            idle = 0
            seen = r
            val first = base
            var j = w
            while (j < MESSAGES) {
                val p = settleOrder[j]
                var spins = 0
                while (reserved.get() <= p) pause(spins++)
                reorder.settle(first + p)
                j += completers
            }
        }
    }

    @TearDown(Level.Trial)
    fun tearDown() {
        running = false
        workers.forEach { it.join() }
        workers.clear()
        System.err.println(
            "coalescing impl=$impl completers=$completers order=$order capacity=$capacity: " +
                "${"%.1f".format(total.toDouble() / retiringCalls.coerceAtLeast(1))} acks per retire that retired, " +
                "$retireCalls retire calls",
        )
    }

    @Benchmark
    fun run(): Long {
        base = total
        reserved.set(0)
        round.incrementAndGet()
        var r = 0
        var retired = 0
        var spins = 0
        while (retired < MESSAGES) {
            val before = r
            while (r < MESSAGES && reorder.tryReserve(r.toLong())) r++
            if (r != before) reserved.set(r.toLong())
            val n = reorder.retire()
            retireCalls++
            if (n == 0) {
                pause(spins++)
            } else {
                spins = 0
                retiringCalls++
                retired += n
            }
        }
        total += MESSAGES
        return reorder.acks
    }
}

/**
 * The floors. [serial]: each message handled and acked on the lane, nothing reordered (a plain ack). [ringOnLane]: the
 * ring with no other thread: reserve, settle and retire per message.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@OperationsPerInvocation(MESSAGES)
open class OrderedCompletionFloor {
    private val ring = OrderedRing(16, LaneWake { })
    private var acks = 0L

    @Benchmark
    fun serial(): Long {
        for (p in 0 until MESSAGES) acks += p
        return acks
    }

    @Benchmark
    fun ringOnLane(): Long {
        for (p in 0 until MESSAGES) {
            val seq = ring.reserve(p.toLong(), Nanos(0), { error("full") }) { it }
            ring.settle(seq, Settlement.Done)
            ring.retire { payload, _ -> acks += payload }
        }
        return acks
    }
}
