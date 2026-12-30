@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, kotlin.contracts.ExperimentalContracts::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.Leases
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.runBlocking
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/**
 * The receiver-scope verbs cost what the parameter form cost: nothing. A read whose block is a `Lent.() -> R` receiver
 * lambda over bytes that are there, and the guarded lend a datagram receive makes around each datagram (a lease taken,
 * the bytes read through it, the lease ended), allocate 0 B per call on the calling thread. `jvmAllocationC1Test` runs
 * the same with C2 off, where nothing is scalar-replaced and an escaping receiver or a boxed lease would show.
 */
class ScopeShapeAllocationTest {
    private inline fun leastBytes(round: () -> Unit): List<Long> {
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().id
        return AllocationWindows.roundsOn(longArrayOf(id), ROUNDS) { round() }.all(0)
    }

    /** Bytes that are always there: the one buffer, rewound each time. */
    private class Endless(
        private val bytes: ReadBuffer,
    ) : ChunkReads {
        override fun now(): Any {
            bytes.position(0)
            return bytes
        }

        override suspend fun next(deadline: Duration): Any = error("the bytes are always there")

        override fun giveBack(bytes: ReadBuffer) = Unit
    }

    private class Link(
        reads: ChunkReads,
    ) : ByteIn {
        override val readPolicy: Deadline = Deadline.UntilClosed

        override val scopedReads: ScopedReads = ChunkedReads(reads, clock = MonotonicClock)
    }

    /** A source with nothing at its first look, then the same bytes at its wait: the read takes the waiting loop. */
    private class LateBytes(
        private val bytes: ReadBuffer,
    ) : ChunkReads {
        override fun now(): Any = com.ditchoom.io.chunk.NotNow

        override suspend fun next(deadline: Duration): Any {
            bytes.position(0)
            return bytes
        }

        override fun giveBack(bytes: ReadBuffer) = Unit
    }

    /**
     * The deadline a bounded wait measures is read from the clock the link was given: reading it costs nothing on the
     * process's clock, bounded or not.
     */
    @Test
    fun aBoundedReadThatWaitsAllocatesNothingOnTheProcessClock() =
        runBlocking {
            val buffer = BufferFactory.Default.allocate(MESSAGE.bytes)
            repeat(MESSAGE) { buffer.writeByte(1) }
            buffer.resetForRead()
            val reads = ChunkedReads(LateBytes(buffer), clock = MonotonicClock)
            val link =
                object : ByteIn {
                    override val readPolicy: Deadline = Deadline.Within(kotlin.time.Duration.parse("30s"))
                    override val scopedReads: ScopedReads = reads
                }
            var sum = 0L
            val rounds =
                leastBytes {
                    repeat(OPS) {
                        link
                            .read {
                                sum += remaining
                                skip()
                            }.fold({ }, { error("$it") })
                    }
                }
            assertEquals(0L, rounds.min(), "bytes per round of $OPS bounded reads that wait: $rounds (sum $sum)")
        }

    @Test
    fun aReadWhoseBlockIsAReceiverAllocatesNothing() =
        runBlocking {
            val buffer = BufferFactory.Default.allocate(MESSAGE.bytes)
            repeat(MESSAGE) { buffer.writeByte(1) }
            buffer.resetForRead()
            val link = Link(Endless(buffer))
            var sum = 0L
            val rounds =
                leastBytes {
                    repeat(OPS) {
                        link.read { sum += remaining + readByte() }.fold({ }, { error("$it") })
                    }
                }
            assertEquals(0L, rounds.min(), "bytes per round of $OPS receiver reads: $rounds (sum $sum)")
        }

    /** A link that takes every write at once, in place: the bytes are moved past, nothing kept. */
    private class Sink : WriteRoute {
        @OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)
        override val clock: Clock = VirtualClock()

        var taken = 0L

        override fun now(bytes: ReadBuffer): Any {
            taken += bytes.remaining()
            bytes.position(bytes.limit())
            return Unit
        }

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) {
            for (bytes in buffers) write(bytes, deadline)
        }

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) {
            now(bytes)
        }
    }

    /**
     * A proxy's forward: `read { }` lends the link's bytes and `write(this)` sends them on in place, inside the block.
     * Nothing is copied and nothing allocated, C1 included; the read's buffer goes back when the block ends.
     */
    @Test
    fun aReadForwardedInPlaceByWriteAllocatesNothing() =
        runBlocking {
            val buffer = BufferFactory.Default.allocate(MESSAGE.bytes)
            repeat(MESSAGE) { buffer.writeByte(1) }
            buffer.resetForRead()
            val input = Link(Endless(buffer))
            val sink = Sink()
            val output =
                object : ByteOut {
                    override val writePolicy: Deadline = Deadline.UntilClosed
                    override val scopedSends: ScopedSends = ChunkedSends(sink, ThrownFailures { throw it })
                }
            val rounds =
                leastBytes {
                    repeat(OPS) {
                        input
                            .read {
                                // The write's own outcome is looked at here: returned from the block, an Outcome inside
                                // the read's Outcome is boxed (16 B), value class in value class.
                                output.write(this).fold({ }, { error("$it") })
                            }.fold({ }, { error("$it") })
                    }
                }
            assertEquals(0L, rounds.min(), "bytes per round of $OPS forwarded reads: $rounds (taken ${sink.taken})")
        }

    /** The documented forwarding shape, [forwardTo]: the write's failure travels without an Outcome boxed in an Outcome. */
    @Test
    fun forwardToAllocatesNothing() =
        runBlocking {
            val buffer = BufferFactory.Default.allocate(MESSAGE.bytes)
            repeat(MESSAGE) { buffer.writeByte(1) }
            buffer.resetForRead()
            val input = Link(Endless(buffer))
            val sink = Sink()
            val output =
                object : ByteOut {
                    override val writePolicy: Deadline = Deadline.UntilClosed
                    override val scopedSends: ScopedSends = ChunkedSends(sink, ThrownFailures { throw it })
                }
            val rounds = leastBytes { repeat(OPS) { input.forwardTo(output).fold({ }, { error("$it") }) } }
            assertEquals(0L, rounds.min(), "bytes per round of $OPS forwardTo calls: $rounds (taken ${sink.taken})")
        }

    /** A datagram receive's guard, as a connection's `datagrams.receiveEach` makes it: one lease per datagram, ended after the block. */
    private inline fun guarded(
        datagram: ReadBuffer,
        stripe: Int,
        block: Lent.() -> Unit,
    ) {
        contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
        val lease = Leases.lend(datagram, stripe)
        try {
            Lent(lease).block()
        } finally {
            Leases.end(lease)
        }
    }

    @Test
    fun aGuardedLentDatagramAllocatesNothingAndItsCostIsReported() {
        val datagram = BufferFactory.Default.allocate(MESSAGE.bytes)
        repeat(MESSAGE) { datagram.writeByte(2) }
        val stripe = Leases.stripe()
        var sum = 0L
        val rounds =
            leastBytes {
                repeat(OPS) {
                    datagram.position(0)
                    guarded(datagram, stripe) { sum += remaining + readByte() }
                }
            }
        assertEquals(0L, rounds.min(), "bytes per round of $OPS guarded datagrams: $rounds (sum $sum)")
        // The unguarded form of the same loop, for the report: what the guard adds is the difference.
        val plain =
            leastBytes {
                repeat(OPS) {
                    datagram.position(0)
                    sum += datagram.remaining() + datagram.readByte()
                }
            }
        println("guarded datagram: ${rounds.min() / OPS} B/op; unguarded: ${plain.min() / OPS} B/op ($JIT)")
        val ns =
            nanosPerOp {
                datagram.position(0)
                guarded(datagram, stripe) { sum += remaining + readByte() }
            }
        val plainNs =
            nanosPerOp {
                datagram.position(0)
                sum += datagram.remaining() + datagram.readByte()
            }
        println("guarded datagram: $ns ns/op; unguarded: $plainNs ns/op ($JIT, sum $sum)")
    }

    private inline fun nanosPerOp(op: () -> Unit): Double {
        repeat(WARM_UP * OPS) { op() }
        var best = Double.MAX_VALUE
        repeat(ROUNDS) {
            val start = System.nanoTime()
            repeat(TIMED_OPS) { op() }
            best = minOf(best, (System.nanoTime() - start).toDouble() / TIMED_OPS)
        }
        return best
    }

    private companion object {
        const val MESSAGE = 64
        const val OPS = 1_000
        const val TIMED_OPS = 2_000_000
        const val WARM_UP = 3_000
        const val ROUNDS = 8
        val JIT: String = if (System.getProperty("java.vm.info").orEmpty().contains("compiled")) "tiered" else "?"
    }
}
