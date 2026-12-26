@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.SeatedDescriptor
import com.ditchoom.tcp.OurDirection
import com.ditchoom.tcp.fewestObjects
import com.ditchoom.tcp.setNonBlocking
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.posix.AF_UNIX
import platform.posix.SOCK_STREAM
import platform.posix.socketpair
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A read, a lone write, a gather and a read that finds nothing make no object on the epoll engine's channel. Counted as the objects the
 * collector sweeps and keeps over [OPS] calls, the fewest of several windows, so a debug test binary is as good as the release one.
 */
class LinuxSeatChannelAllocationTests {
    @Test
    fun aReadAndAWriteMakeNoObject() {
        val numbers = IntArray(2)
        check(numbers.usePinned { socketpair(AF_UNIX, SOCK_STREAM, 0, it.addressOf(0)) } == 0)
        val held =
            numbers.map {
                setNonBlocking(it)
                SeatedDescriptor(it)
            }
        val (out, into) = held.map { LinuxSeatChannel(it, OurDirection()) }
        val native = BufferFactory.deterministic()
        val parts = Array<ReadBuffer?>(3) { native.allocate(64.bytes) }
        val lone = arrayOfNulls<ReadBuffer>(1).also { it[0] = parts[0] }
        val room = native.allocate(256.bytes)

        val made =
            fewestObjects(OPS) {
                for (i in 0 until 3) parts[i]!!.position(0)
                check(out.write(parts, 3) == 192L)
                room.resetForWrite()
                check(into.read(room) == 192)
                parts[0]!!.position(0)
                check(out.write(lone, 1) == 64L)
                room.resetForWrite()
                check(into.read(room) == 64)
                check(into.read(room) == 0)
            }
        println("[epoll seat channel allocation] $made objects over $OPS passes of five calls")
        for (part in parts) (part as com.ditchoom.buffer.PlatformBuffer).freeNativeMemory()
        room.freeNativeMemory()
        out.closeNow()
        into.closeNow()
        val never = TcpSeat.loops.next { throw it }.neverSeated()
        held.forEach { it.leave(never) }
        assertTrue(made <= SLACK, "$OPS passes made $made objects")
    }

    private companion object {
        const val OPS = 2_000

        /** What the counting itself makes, far below one object a pass. */
        const val SLACK = 200L
    }
}
