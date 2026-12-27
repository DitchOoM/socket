@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LastWord
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.SeatedDescriptor
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.edge.awaitDescriptorClosesEnded
import com.ditchoom.tcp.AdaptiveReadSize
import com.ditchoom.tcp.OurDirection
import com.ditchoom.tcp.setNonBlocking
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.completeWith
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
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** How a seat reads to the end, and how its graceful close goes on when the kernel is short of something: on a pair of descriptors and a real loop. */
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

    /** [block] runs while the loop is inside a task, so the loop looks at its sockets only after it. */
    private suspend fun ChannelLoop.whileHeld(block: () -> Unit) {
        val ran = CompletableDeferred<Unit>()
        submit(
            object : LoopTask() {
                override fun run(loop: ChannelLoop) {
                    ran.completeWith(runCatching(block))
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

    private fun IntArray.peerSends(vararg bytes: Byte) =
        assertEquals(bytes.size, bytes.usePinned { write(this[1], it.addressOf(0), bytes.size.convert()) }.toInt())

    /** What the kernel answered each read of a seat on the first of [ends]. */
    private class Answers(
        private val descriptor: SeatedDescriptor,
        val list: ArrayList<Int> = ArrayList(),
        private val real: SeatChannel = LinuxSeatChannel(descriptor, OurDirection()),
    ) : SeatChannel by real {
        override fun read(into: PlatformBuffer): Int = real.read(into).also { list += it }

        /** As a connection closes: the seat lets go of the descriptor, and its owner shuts it. */
        suspend fun close(seat: TcpSeat) {
            seat.close()
            descriptor.shut(LastWord.End)
            awaitDescriptorClosesEnded()
        }
    }

    /** The next bytes, and how many the last chunk had. */
    private suspend fun TcpSeat.readSome(): Int {
        val bytes = withTimeout(10.seconds) { read(Duration.INFINITE) { EndOfStream() } }
        return bytes.remaining().also { chunks.giveBack(bytes) }
    }

    /**
     * Bytes and the peer's end reach the socket before the loop looks. The chunk does not fill its buffer, so the next read does not ask
     * the kernel, and the end behind the chunk must reach it all the same: the kernel reports it for as long as it is there.
     */
    @Test
    fun anEndThatCameWithTheLastBytesIsReadAfterThemWithNoCallThatFindsNothing() =
        runBlocking<Unit> {
            val ends = pair()
            val answers = Answers(SeatedDescriptor(ends[0]))
            val seat = seatOn(answers)
            val first = async(start = CoroutineStart.UNDISPATCHED) { seat.readSome() }
            seat.loop.whileHeld {
                ends.peerSends(1, 2, 3)
                close(ends[1])
            }
            assertEquals(3, first.await())
            assertFailsWith<EndOfStream> { seat.readSome() }
            assertEquals(listOf(0, 3, -1), answers.list, "the first look found nothing, and no other did")
            answers.close(seat)
        }

    /** Bytes that come once the last chunk was taken, whichever side meets them first: the loop with nobody waiting, or the wait. */
    @Test
    fun bytesThatComeBetweenTwoReadsAreReadWithNoCallThatFindsNothing() =
        runBlocking<Unit> {
            val ends = pair()
            val answers = Answers(SeatedDescriptor(ends[0]))
            val seat = seatOn(answers)
            val first = async(start = CoroutineStart.UNDISPATCHED) { seat.readSome() }
            ends.peerSends(1)
            assertEquals(1, first.await())
            ends.peerSends(1, 2)
            seat.loop.turns()
            assertEquals(2, seat.readSome(), "the loop saw them first, and stopped watching")
            assertEquals(listOf(0, 1, 2), answers.list)
            answers.close(seat)
            close(ends[1])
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
