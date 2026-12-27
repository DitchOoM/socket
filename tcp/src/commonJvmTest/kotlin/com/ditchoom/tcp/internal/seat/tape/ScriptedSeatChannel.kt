@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat.tape

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.internal.seat.SeatChannel
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException

/**
 * A [SeatChannel] with no socket under it: each call is answered by the next step of a tape, the way the operating system answered it
 * when the tape was made. A call that is not the tape's next one is a divergence: the first is kept in [divergence] (the seat swallows
 * what a channel throws, so a test reads it after the run) and the call fails. Nothing here is a switch of the engine; the engine
 * under test is the seat above it.
 *
 * [handle] is what the loop can seat: a channel nothing reads and writes, only registered on a loop that never runs; the calls that
 * close the socket close it.
 */
internal class ScriptedSeatChannel(
    private val steps: List<SeatStep>,
    /** What the loop seats: closing it is what the operating system does to a closed socket, so the loop's key goes invalid as it would. */
    private val handle: java.nio.channels.SocketChannel,
    private val gate: ReadyGate = ReadyGate(),
) : SeatChannel {
    override val socket = SocketRef(handle)

    private var cursor = 0

    /** The first call the tape did not have next, said in words; none while the seat does what the tape did. */
    var divergence: String? = null
        private set

    /** The next recorded step, nothing consumed. */
    fun next(): SeatStep? = steps.getOrNull(cursor)

    /** What the tape still holds that the seat never asked for. */
    fun left(): List<SeatStep> = steps.drop(cursor)

    /** The poller's turn: the tape's next step is a readiness, which is played now ([ops]); none when it is not. */
    fun takeReady(): Int? {
        val step = next() as? SeatStep.Ready ?: return null
        cursor++
        return step.ops
    }

    private fun diverge(call: String): TransportException {
        if (divergence == null) {
            divergence = "the seat called $call where the tape (step $cursor of ${steps.size}) had ${next() ?: "nothing more"}"
        }
        return TransportException(ClosedFault.LoopStopped)
    }

    override fun read(into: PlatformBuffer): Int {
        when (val step = next()) {
            is SeatStep.Read -> {
                if (into.remaining() < step.bytes.size) throw diverge("read into ${into.remaining()} bytes of room")
                cursor++
                val room = into.remaining()
                for (b in step.bytes) into.writeByte(b)
                gate.read(step.bytes.size, room)
                return step.bytes.size
            }
            SeatStep.ReadNothing -> {
                cursor++
                gate.read(0)
                return 0
            }
            SeatStep.ReadEnd -> {
                cursor++
                gate.read(-1)
                return -1
            }
            is SeatStep.ReadFailed -> {
                cursor++
                gate.read(-1)
                throw step.fault.toException()
            }
            else -> throw diverge("read")
        }
    }

    override fun write(
        sources: Array<ReadBuffer?>,
        count: Int,
    ): Long = played(sources, count, Long.MAX_VALUE)

    override fun writeCapped(
        sources: Array<ReadBuffer?>,
        count: Int,
        max: Long,
    ): Long = played(sources, count, max)

    private fun played(
        sources: Array<ReadBuffer?>,
        count: Int,
        max: Long,
    ): Long {
        val offered = SourceBytes.of(sources, count, max)
        when (val step = next()) {
            is SeatStep.Write -> {
                if (step.requested != offered.size.toLong()) throw diverge("write of ${offered.size} bytes")
                val n = step.accepted.size
                for (i in 0 until n) {
                    if (offered[i] != step.accepted[i]) throw diverge("write whose byte $i differs from the tape's")
                }
                cursor++
                advance(sources, count, n)
                gate.write(offered.size, n)
                return n.toLong()
            }
            is SeatStep.WriteFailed -> {
                if (step.requested != offered.size.toLong()) throw diverge("write of ${offered.size} bytes")
                cursor++
                throw step.fault.toException()
            }
            else -> throw diverge("write of ${offered.size} bytes")
        }
    }

    /** What the kernel does with the bytes it took: the buffers' positions move past them. */
    private fun advance(
        sources: Array<ReadBuffer?>,
        count: Int,
        bytes: Int,
    ) {
        var left = bytes
        for (i in 0 until count) {
            if (left == 0) return
            val s = sources[i]!!
            val take = minOf(left, s.remaining())
            s.position(s.position() + take)
            left -= take
        }
    }

    override fun finishConnect(dialing: WhileDialing): Boolean {
        val step = next() as? SeatStep.FinishConnect ?: throw diverge("finishConnect")
        cursor++
        return step.done
    }

    override fun endOutput() = expect(SeatStep.EndOutput, "endOutput")

    override fun closeNow() {
        expect(SeatStep.CloseNow, "closeNow")
        handle.close()
    }

    override fun abortNow() {
        expect(SeatStep.AbortNow, "abortNow")
        handle.close()
    }

    private fun expect(
        step: SeatStep,
        call: String,
    ) {
        if (next() !== step) {
            // These calls never throw into the seat: the divergence is kept for the test.
            diverge(call)
            return
        }
        cursor++
    }

    override fun discard(): Int {
        val step = next() as? SeatStep.Discard ?: throw diverge("discard")
        cursor++
        gate.read(step.n)
        return step.n
    }

    override fun failureOf(failure: Exception): Throwable =
        if (failure is TransportException) failure else TransportException(ClosedFault.LoopStopped, failure)
}

/**
 * Which operations the loop watches the socket for, from the results the channel gave: a read that did not fill its room emptied the
 * socket, so the next waits for the poller's read; a write that took less than it was offered waits for its write. Only a live run reads
 * it (to know what to wait for).
 */
internal class ReadyGate {
    var readWaits = false
        private set
    var writeWaits = false
        private set

    /** What a read gave, or a drop of what arrived; [room] is what it had, 1 for one that says only whether something was there. */
    fun read(
        result: Int,
        room: Int = 1,
    ) {
        readWaits = result in 0 until room
    }

    fun write(
        offered: Int,
        taken: Int,
    ) {
        writeWaits = taken < offered
    }
}
