@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.SeatedDescriptor
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.tcp.AdaptiveReadSize
import com.ditchoom.tcp.OurDirection
import com.ditchoom.tcp.setNonBlocking
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.AF_UNIX
import platform.posix.O_RDONLY
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.open
import platform.posix.socketpair
import platform.posix.write
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** How a seat's graceful close goes on when the kernel is short of something: on a pair of descriptors and a real loop. */
class LinuxSeatEndsTests {
    private fun pair(): IntArray {
        val ends = IntArray(2)
        check(ends.usePinned { socketpair(AF_UNIX, SOCK_STREAM, 0, it.addressOf(0)) } == 0)
        ends.forEach { setNonBlocking(it) }
        return ends
    }

    private fun seatOn(channel: SeatChannel) =
        TcpSeat(channel, TcpSeat.loops.next { throw it }, RawChunks(sharedSeatReads, AdaptiveReadSize(1024.bytes)))

    /** Two passes of the loop, of which the second began after this call. */
    private suspend fun ChannelLoop.turns() =
        repeat(2) {
            val ran = CompletableDeferred<Unit>()
            submit(
                object : LoopTask() {
                    override fun run(loop: ChannelLoop) {
                        ran.complete(Unit)
                    }

                    override fun gone(end: LoopStopped) {
                        ran.completeExceptionally(end.cause)
                    }
                },
            )
            ran.await()
        }

    /** What the kernel refuses to watch (the user's limit of watches, no memory), stood in for by a regular file. */
    @Test
    fun aCloseWhoseWatchIsRefusedSendsItsEndAndNoReset() =
        runBlocking<Unit> {
            val ends = pair()
            val file = open("/proc/self/exe", O_RDONLY)
            val calls = ArrayList<String>()
            val real = LinuxSeatChannel(SeatedDescriptor(ends[0]), OurDirection())
            val seat =
                seatOn(
                    object : SeatChannel by real {
                        override val socket = SocketRef { PollHandle.Descriptor(file) }

                        override fun endOutput() {
                            calls += "end"
                            real.endOutput()
                        }

                        override fun closeNow() {
                            calls += "close"
                            real.closeNow()
                        }

                        override fun abortNow() {
                            calls += "reset"
                            real.abortNow()
                        }
                    },
                )
            val message = BufferFactory.Default.allocate(5.bytes)
            repeat(5) { message.writeByte(1) }
            message.resetForRead()
            assertEquals(5, seat.writer.write(message), "all of it is the kernel's")
            message.freeIfNeeded()
            val over = CompletableDeferred<Unit>()
            check(seat.finish(Runnable { over.complete(Unit) }))
            withTimeout(10.seconds) { over.await() }
            assertEquals(listOf("end", "close"), calls)
            close(ends[1])
            close(file)
        }

    /** The kernel has bytes for us and no memory to give them with: the socket stays readable, and the drain must wait its pause out. */
    @Test
    fun aDrainThatIsShortOfMemoryWaitsItsPauseOut() =
        runBlocking<Unit> {
            val ends = pair()
            assertEquals(1, byteArrayOf(1).usePinned { write(ends[1], it.addressOf(0), 1.convert()) }.toInt())
            val asked = AtomicInt(0)
            val real = LinuxSeatChannel(SeatedDescriptor(ends[0]), OurDirection())
            val seat =
                seatOn(
                    object : SeatChannel by real {
                        override val pauseBeforeRead: Duration get() = 1.hours

                        override fun discard(): Int {
                            asked.incrementAndGet()
                            return 0
                        }
                    },
                )
            val over = CompletableDeferred<Unit>()
            check(seat.finish(Runnable { over.complete(Unit) }))
            repeat(10) { seat.loop.turns() }
            assertEquals(1, asked.value, "asked again at every pass")
            seat.endDrain()
            withTimeout(10.seconds) { over.await() }
            close(ends[1])
        }
}
