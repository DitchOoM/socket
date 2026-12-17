package com.ditchoom.sansio

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A session's steady state allocates nothing: a caller reserves a place, submits a pooled op, the lane's turn runs it,
 * the machine settles it in its flush and the op is settled; with a carrier under the machine and without. Each round
 * is measured on its own and the smallest must be 0 B (a JIT compile request's one-off string resolution lands in one
 * round; a per-operation allocation shows in all). Run it also with `-XX:TieredStopAtLevel=1`: a gate that passes only
 * because C2's escape analysis removed an allocation is not a gate.
 */
class SessionAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private class Owed(
        private val session: Session,
    ) : Machine {
        private val owed = LongArray(OPS)
        private var count = 0
        var settled = 0L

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
            for (k in 0 until count) settled += session.settle(Seq(owed[k]), OpResult(k.toLong())).raw
            count = 0
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private class Factory : MachineFactory {
        lateinit var machine: Owed

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = Owed(session).also { machine = it }

        override fun verdict(end: Failure): Failure = End.WeFinished
    }

    private class Pooled(
        private val factory: Factory,
    ) : Op() {
        override fun save(into: CallBuilder) = Unit

        var seq = Seq(0)
        var outcomes = 0L

        override fun run(now: Nanos) = factory.machine.owe(seq)

        override fun settled(outcome: OpResult) {
            outcomes += outcome.raw
        }

        override fun ended(end: Failure) = Unit
    }

    /** Passes every flush through; the carrier's machine is one more layer on the lane. */
    private class PassThrough(
        private val above: Machine,
    ) : Machine {
        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want = above.onBytes(input, mark, now)

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next = above.onFlush(out, now)

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = above.onEnd(end, now)
    }

    private object NoOutput : Outlet {
        override fun buffer(): WriteBuffer = throw UnsupportedOperationException()

        override fun cut(mark: Mark) = Unit

        override fun link(
            body: ByteSegments,
            mark: Mark,
        ): Put = Put.Full
    }

    @Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
    private fun gate(carried: Boolean) {
        val factory = Factory()
        val session = Session(factory, Limits.Default.withMaxInFlightOps(OPS), Reconnect.Never)
        val driven = if (carried) session.driven.under { above, _ -> PassThrough(above) } else session.driven
        driven.opened(LinkInfo.ByteStream, LaneWake { }, Nanos(0))
        val ops = Array(OPS) { Pooled(factory) }
        var now = 0L

        fun round() {
            repeat(BATCHES) {
                for (op in ops) {
                    session.reserve(op, { throw AssertionError("full") }, { throw AssertionError("ended") }) { op.seq = it }
                    val _ = session.submit(op.seq)
                }
                val _ = driven.onFlush(NoOutput, Nanos(now++))
            }
        }
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().id
        val perRound =
            LongArray(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                round()
                threads.getThreadAllocatedBytes(id) - before
            }
        assertEquals(0L, perRound.min(), "bytes per round of ${BATCHES * OPS} operations: ${perRound.toList()}")
        assertEquals(0, session.table.inFlight)
    }

    @Test
    fun reserveSubmitRunSettleAllocatesNothing() = gate(carried = false)

    @Test
    fun throughACarrierItAllocatesNothing() = gate(carried = true)

    private companion object {
        const val OPS = 64
        const val WARM_UP = 2_000
        const val ROUNDS = 8
        const val BATCHES = 200
    }
}
