@file:OptIn(ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat.tape

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LayerLane
import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.internal.seat.SeatChannel
import com.ditchoom.transport.TransportException

/**
 * A [SeatChannel] that tells a tape what [inner] did for each call, in the order the calls came, and changes nothing: it returns
 * what the inner channel returned and throws what it threw. Test code only: it is made by the recording tests, never by a connection,
 * so no engine of the published library has a switch for it. The bytes a read took and a write sent are copied into the tape (they
 * are the scenario's synthetic payload).
 */
internal class RecordingSeatChannel(
    private val inner: SeatChannel,
    private val lane: LayerLane,
    private val gate: ReadyGate,
) : SeatChannel by inner {
    override fun read(into: PlatformBuffer): Int {
        val before = into.position()
        val room = into.remaining()
        val n =
            try {
                inner.read(into)
            } catch (e: TransportException) {
                lane.tell("read-failed", TapeFault.of(e).code)
                gate.read(-1)
                throw e
            }
        gate.read(n, room)
        if (n > 0) lane.tell("read", copyOf(into, before, n), n.toLong()) else lane.tell("read", n.toLong())
        return n
    }

    override fun write(
        sources: Array<ReadBuffer?>,
        count: Int,
    ): Long {
        val offered = SourceBytes.of(sources, count)
        return told(offered.size.toLong(), offered) { inner.write(sources, count) }
    }

    override fun writeCapped(
        sources: Array<ReadBuffer?>,
        count: Int,
        max: Long,
    ): Long {
        val offered = SourceBytes.of(sources, count, max)
        return told(offered.size.toLong(), offered) { inner.writeCapped(sources, count, max) }
    }

    private inline fun told(
        requested: Long,
        offered: ByteArray,
        send: () -> Long,
    ): Long {
        val taken =
            try {
                send()
            } catch (e: TransportException) {
                lane.tell("write-failed", requested, TapeFault.of(e).code)
                throw e
            }
        gate.write(offered.size, taken.toInt())
        if (taken > 0) lane.tell("write", wrap(offered.copyOfRange(0, taken.toInt())), requested) else lane.tell("write", requested)
        return taken
    }

    override fun finishConnect(dialing: WhileDialing): Boolean =
        inner.finishConnect(dialing).also {
            lane.tell("finish-connect", if (it) 1 else 0)
        }

    override fun endOutput() {
        inner.endOutput()
        lane.tell("end-output")
    }

    override fun discard(): Int =
        inner.discard().also {
            gate.read(it)
            lane.tell("discard", it.toLong())
        }

    override fun closeNow() {
        inner.closeNow()
        lane.tell("close-now")
    }

    override fun abortNow() {
        inner.abortNow()
        lane.tell("abort-now")
    }

    private fun copyOf(
        buffer: PlatformBuffer,
        from: Int,
        n: Int,
    ): ReadBuffer {
        val out = BufferFactory.managed().allocate(n.bytes)
        for (i in 0 until n) out.writeByte(buffer[from + i])
        out.resetForRead()
        return out
    }

    private fun wrap(bytes: ByteArray): ReadBuffer {
        val out = BufferFactory.managed().allocate(bytes.size.bytes)
        for (b in bytes) out.writeByte(b)
        out.resetForRead()
        return out
    }
}

/** The bytes a gather offers, read without moving any buffer. */
internal object SourceBytes {
    fun of(
        sources: Array<ReadBuffer?>,
        count: Int,
        max: Long = Long.MAX_VALUE,
    ): ByteArray {
        var left = max
        val out = java.io.ByteArrayOutputStream()
        for (i in 0 until count) {
            val s = sources[i]!!
            val take = minOf(left, s.remaining().toLong()).toInt()
            val at = s.position()
            for (k in 0 until take) out.write(s[at + k].toInt())
            left -= take
            if (left <= 0) break
        }
        return out.toByteArray()
    }
}
