@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.benchmark

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val OPS = 4096
private const val PLACES = 256

/** Spins briefly, then yields. */
private fun idle(spins: Int) {
    if (spins < 64) Thread.onSpinWait() else Thread.yield()
}

/** Settles, in its flush, every place whose op ran since the last flush. */
private class Settler : Machine {
    lateinit var session: Session
    private val owed = LongArray(PLACES)
    private var count = 0

    fun owe(seq: Seq) {
        owed[count++] = seq.raw
    }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want = Want.More

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        for (k in 0 until count) session.settle(Seq(owed[k]), OpResult(0))
        count = 0
        return Next.Idle
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = Unit
}

private class OneMachine(
    val machine: Settler,
) : MachineFactory {
    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = machine.also { it.session = session }

    override fun verdict(end: Failure): Failure = End.WeFinished
}

private object NoOutput : Outlet {
    override fun buffer(): WriteBuffer = throw UnsupportedOperationException()

    override fun cut(mark: Mark) = Unit

    override fun link(
        body: ByteSegments,
        mark: Mark,
    ): Put = Put.Full
}

/** A pooled op: free again once settled; counts settlements for the lane. */
private class Pooled(
    private val machine: Settler,
    private val settled: AtomicLong,
) : Op() {
    override fun save(into: CallBuilder) = Unit

    @Volatile var free = true
    var seq = Seq(0)

    override fun run(now: Nanos) = machine.owe(seq)

    override fun settled(outcome: OpResult) {
        free = true
        settled.lazySet(settled.get() + 1)
    }

    override fun ended(end: Failure) = Unit
}

/**
 * D10, the session's inbox and in-flight table: [callers] threads each reserve and submit their share of [OPS] pooled
 * ops; the lane (the benchmark thread) runs turns, which drain the inbox, run each op, and the machine settles every
 * one in its flush. Time and allocation are per op. [onLane] is the floor: one thread reserves, submits, turns and
 * settles each op in place. Compare with `OrderedCompletionFloor.ringOnLane` (D9).
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@OperationsPerInvocation(OPS)
open class SessionInbox {
    @Param("1", "8", "64")
    var callers = 0

    private val settled = AtomicLong()
    private val round = AtomicLong()
    private val wakes = AtomicInteger()
    private lateinit var machine: Settler
    private lateinit var session: Session
    private val workers = ArrayList<Thread>()

    @Volatile private var running = true

    @Setup(Level.Trial)
    fun setUp() {
        machine = Settler()
        session = Session(OneMachine(machine), Limits.Default.withMaxInFlightOps(PLACES), Reconnect.Never)
        session.driven.opened(LinkInfo.ByteStream, LaneWake { wakes.incrementAndGet() }, Nanos(0))
        running = true
        repeat(callers) { w -> workers += Thread({ call(w) }, "caller-$w").apply { isDaemon = true }.also { it.start() } }
    }

    private fun call(w: Int) {
        val pool = Array(maxOf(1, PLACES / callers)) { Pooled(machine, settled) }
        val share = OPS / callers
        var seen = 0L
        var spins = 0
        while (running) {
            val r = round.get()
            if (r == seen) {
                idle(spins++)
                continue
            }
            spins = 0
            seen = r
            var k = 0
            while (k < share) {
                val op = pool[k % pool.size]
                while (!op.free) idle(spins++)
                op.free = false
                while (!place(op)) idle(spins++)
                session.submit(op.seq)
                k++
            }
        }
    }

    private fun place(op: Pooled): Boolean =
        session.reserve(op, { false }, { throw IllegalStateException("ended") }) { seq ->
            op.seq = seq
            true
        }

    @TearDown(Level.Trial)
    fun tearDown() {
        running = false
        workers.forEach { it.join() }
        workers.clear()
    }

    @Benchmark
    fun lane(): Long {
        val target = settled.get() + (OPS / callers) * callers
        round.incrementAndGet()
        var spins = 0
        var now = 0L
        while (settled.get() < target) {
            session.driven.onFlush(NoOutput, Nanos(now++))
            idle(spins++)
            if (spins > 64) spins = 0
        }
        return settled.get()
    }
}

/** The floor: reserve, submit, one turn and the settle, per op, on one thread. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@OperationsPerInvocation(OPS)
open class SessionInboxFloor {
    private val settled = AtomicLong()
    private val machine = Settler()
    private val session = Session(OneMachine(machine), Limits.Default.withMaxInFlightOps(PLACES), Reconnect.Never)
    private val op = Pooled(machine, settled)

    init {
        session.driven.opened(LinkInfo.ByteStream, LaneWake { }, Nanos(0))
    }

    @Benchmark
    fun onLane(): Long {
        for (k in 0 until OPS) {
            session.reserve(op, { throw IllegalStateException("full") }, { throw IllegalStateException("ended") }) { op.seq = it }
            session.submit(op.seq)
            session.driven.onFlush(NoOutput, Nanos(k.toLong()))
        }
        return settled.get()
    }
}
