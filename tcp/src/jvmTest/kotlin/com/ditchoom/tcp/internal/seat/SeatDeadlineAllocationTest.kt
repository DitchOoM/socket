package com.ditchoom.tcp.internal.seat

import com.ditchoom.tcp.TcpConfig
import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.locks.LockSupport
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A deadline costs a seat's read or write nothing until the operation has to wait: with a finite deadline, a read that
 * finds bytes, one that waits for the loop and a write that completes inline allocate what they do with no deadline, to
 * within [SLACK] bytes (the min of [ROUNDS] rounds, so a compile request's one-off charge does not count). The C1 lane runs
 * this again with C2 off (`:jvmAllocationC1Test`). The timer a deadline used to cost per operation was a coroutine timeout
 * (its job, its child continuation, its context): about 1.8 KB.
 */
class SeatDeadlineAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private enum class Op { InlineRead, ParkedRead, InlineWrite }

    /** Caller-thread bytes per operation, the least over [ROUNDS] rounds. */
    private fun bytesPerOp(
        op: Op,
        deadline: Duration,
    ): Long {
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            val client = SeatTcpClientConnection(TcpConfig.client(TransportConfig.Default))
            val me = Thread.currentThread().threadId()
            val out = ByteArray(1)
            val sink = ByteArray(1)
            val bytes = LongArray(ROUNDS)
            runBlocking {
                client.open(Dial("127.0.0.1", server.localPort))
                val peer = server.accept()
                val request = BufferFactory.Default.allocate(1.bytes)
                try {
                    suspend fun one() {
                        when (op) {
                            Op.InlineRead -> {
                                peer.getOutputStream().write(out)
                                peer.getOutputStream().flush()
                                // Long enough for the byte to reach the client's receive buffer before it reads; a read that parks anyway only adds to both.
                                LockSupport.parkNanos(PARK_NANOS)
                                client.read(Deadline.Within(deadline)) { skip() }.fold({ }, { error("$it") })
                            }
                            Op.ParkedRead -> {
                                val read =
                                    async(start = CoroutineStart.UNDISPATCHED) { client.read(Deadline.Within(deadline)) { skip() } }
                                check(!read.isCompleted) { "the read did not wait" }
                                peer.getOutputStream().write(out)
                                peer.getOutputStream().flush()
                                // Let the loop's wake land before the first yield, so the caller does not spin allocating.
                                // Slow hosts (WSL2) take longer than one park to wake it: park between yields, never spin.
                                do {
                                    LockSupport.parkNanos(PARK_NANOS)
                                    yield()
                                } while (!read.isCompleted)
                                read.getCompleted().fold({ }, { error("$it") })
                            }
                            Op.InlineWrite -> {
                                request.resetForWrite()
                                request.writeByte(1)
                                request.resetForRead()
                                client.writeAvailable(request, deadline)
                                peer.getInputStream().readNBytes(sink, 0, 1)
                            }
                        }
                    }
                    repeat(WARM_UP) { one() }
                    for (i in 0 until ROUNDS) {
                        val before = threads.getThreadAllocatedBytes(me)
                        repeat(OPS_PER_ROUND) { one() }
                        bytes[i] = (threads.getThreadAllocatedBytes(me) - before) / OPS_PER_ROUND
                    }
                } finally {
                    request.freeIfNeeded()
                    client.close()
                    peer.close()
                }
            }
            return bytes.min()
        }
    }

    private fun gate(op: Op) {
        val none = bytesPerOp(op, Duration.INFINITE)
        val finite = bytesPerOp(op, 30.seconds)
        println("$op: $finite B/op with a 30 s deadline, $none B/op with none")
        assertTrue(finite <= none + SLACK, "$op allocates ${finite - none} B/op more with a finite deadline ($finite vs $none)")
    }

    @Test
    fun aReadThatFindsBytesAllocatesNothingForItsDeadline() = gate(Op.InlineRead)

    @Test
    fun aReadThatWaitsForTheLoopAllocatesNothingForItsDeadline() = gate(Op.ParkedRead)

    @Test
    fun aWriteThatCompletesInlineAllocatesNothingForItsDeadline() = gate(Op.InlineWrite)

    private companion object {
        const val WARM_UP = 3000
        const val ROUNDS = 8
        const val OPS_PER_ROUND = 500
        const val SLACK = 96L
        const val PARK_NANOS = 200_000L
    }
}
