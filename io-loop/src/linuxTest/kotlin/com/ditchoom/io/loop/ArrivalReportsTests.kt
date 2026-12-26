@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.loop.edge.ReadinessSeat
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.AF_UNIX
import platform.posix.MSG_DONTWAIT
import platform.posix.SOCK_DGRAM
import platform.posix.close
import platform.posix.recv
import platform.posix.send
import platform.posix.socketpair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A datagram socket that is reported once for what arrives: its interest stays between waits, and what nobody reads wakes no loop. */
class ArrivalReportsTests {
    private class Rig {
        private val ends = IntArray(2).also { check(it.usePinned { fds -> socketpair(AF_UNIX, SOCK_DGRAM, 0, fds.addressOf(0)) } == 0) }
        val loop = ChannelLoop("arrivals").also { it.start() }
        val seat = ReadinessSeat(SocketRef { PollHandle.Descriptor(ends[0], Reports.OnArrival) }, Ops.READ, loop) { }

        fun send() = assertEquals(1, byteArrayOf(7).usePinned { send(ends[1], it.addressOf(0), 1.convert(), 0) }.toInt())

        fun take(): Int = ByteArray(8).usePinned { recv(ends[0], it.addressOf(0), 8.convert(), MSG_DONTWAIT) }.toInt()

        /** Returns once the loop ran a pass that began after this call. */
        suspend fun loopTurn() {
            val ran = CompletableDeferred<Unit>()
            loop.submit(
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

        suspend fun close() {
            seat.close()
            loopTurn()
            ends.forEach { close(it) }
        }
    }

    private fun onRig(block: suspend kotlinx.coroutines.CoroutineScope.(Rig) -> Unit) =
        runBlocking {
            withTimeout(30_000) {
                val rig = Rig()
                block(rig)
                rig.close()
            }
        }

    @Test
    fun aReceiverThatWaitsForEachDatagramAsksTheLoopOnce() =
        onRig { rig ->
            var askedBefore = 0L
            repeat(100) { round ->
                val waiting = async(start = CoroutineStart.UNDISPATCHED) { rig.seat.awaitIncoming() }
                if (round == 0) {
                    rig.loopTurn()
                    askedBefore = rig.loop.wakes
                }
                rig.send()
                assertSame(Readiness.Ready, waiting.await())
                assertEquals(1, rig.take())
            }
            assertEquals(askedBefore, rig.loop.wakes, "a wait after the first woke the loop to ask for interest it had")
        }

    @Test
    fun datagramsNobodyReadsWakeTheLoopOnce() =
        onRig { rig ->
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { rig.seat.awaitIncoming() }
            rig.send()
            waiting.await()
            // Nobody reads from here on. The first of these is the arrival that drops the interest.
            rig.send()
            rig.loopTurn()
            rig.loopTurn()
            val passes = rig.loop.port.passesBegun()
            repeat(100) { rig.send() }
            rig.loopTurn()
            val made = rig.loop.port.passesBegun() - passes
            assertTrue(made <= 4, "$made passes for datagrams nobody waits for")
        }

    /** What came while nobody waited is there for the wait after it, though its arrival was told long ago. */
    @Test
    fun aWaitFindsWhatCameWhileNobodyWaited() =
        onRig { rig ->
            val first = async(start = CoroutineStart.UNDISPATCHED) { rig.seat.awaitIncoming() }
            rig.send()
            first.await()
            assertEquals(1, rig.take())
            rig.send()
            rig.loopTurn()
            rig.loopTurn()
            assertSame(Readiness.Ready, rig.seat.awaitIncoming())
            assertEquals(1, rig.take())
        }
}
