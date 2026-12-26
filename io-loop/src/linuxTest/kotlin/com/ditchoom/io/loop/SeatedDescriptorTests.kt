@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.loop.edge.awaitDescriptorClosesEnded
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import platform.posix.AF_UNIX
import platform.posix.F_GETFD
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.fcntl
import platform.posix.read
import platform.posix.socketpair
import platform.posix.write
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When a descriptor's number may be given to another socket: every order of the parties, forced. */
class SeatedDescriptorTests {
    private fun socketOf(other: (Int) -> Unit = { close(it) }): SeatedDescriptor {
        val ends = IntArray(2)
        check(ends.usePinned { socketpair(AF_UNIX, SOCK_STREAM, 0, it.addressOf(0)) } == 0)
        other(ends[1])
        return SeatedDescriptor(ends[0])
    }

    /** Whether the number still names an open descriptor. */
    private fun held(fd: Int): Boolean = fcntl(fd, F_GETFD) >= 0

    private enum class Party { Call, Shut, Leave }

    @Test
    fun whoeverIsLastOutClosesAndNobodyBefore() {
        val all = Party.entries
        val orders = all.flatMap { a -> (all - a).map { b -> listOf(a, b, (all - a - b).single()) } }
        assertEquals(6, orders.size)
        for (order in orders) {
            val descriptor = socketOf()
            val fd = descriptor.fd
            assertTrue(descriptor.enter(), "$order")
            for ((step, party) in order.withIndex()) {
                assertTrue(held(fd), "$order: closed before step $step")
                when (party) {
                    Party.Call -> descriptor.exit()
                    Party.Shut -> descriptor.shut(LastWord.End)
                    Party.Leave -> descriptor.leave(OffThePoller(0))
                }
            }
            assertFalse(held(fd), "$order: still open")
        }
    }

    @Test
    fun aCallAfterTheShutIsNotMade() {
        val descriptor = socketOf()
        assertEquals("made", descriptor.use("gone") { "made" })
        descriptor.shut(LastWord.End)
        assertFalse(descriptor.isOpen())
        assertEquals("gone", descriptor.use("gone") { "made" })
        descriptor.leave(OffThePoller(0))
    }

    @Test
    fun aSecondShutAndASecondLeaveCloseNothingOfTheSocketThatHasTheNumberByThen() {
        val descriptor = socketOf()
        val fd = descriptor.fd
        descriptor.shut(LastWord.End)
        descriptor.leave(OffThePoller(0))
        val next = socketOf()
        assertEquals(fd, next.fd, "the kernel gives the lowest free number, which is the one just closed")
        descriptor.shut(LastWord.Reset)
        descriptor.leave(OffThePoller(0))
        assertTrue(held(fd))
        next.shut(LastWord.End)
        next.leave(OffThePoller(0))
    }

    @Test
    fun aCloseIsUnderWayFromWhenItsOwnerSaysSoUntilTheDescriptorIsClosed() =
        runBlocking {
            val before = SeatedDescriptor.heldNow
            val descriptor = socketOf()
            assertEquals(before + 1, SeatedDescriptor.heldNow)
            awaitDescriptorClosesEnded() // nobody closes it: it is held, and holds nobody up
            descriptor.closeBegins()
            descriptor.closeBegins()
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) { awaitDescriptorClosesEnded() }
            assertTrue(waiting.isActive, "the goodbye goes on")
            descriptor.shut(LastWord.End)
            assertEquals(before + 1, SeatedDescriptor.heldNow, "a loop still watches it")
            descriptor.leave(OffThePoller(0))
            waiting.join()
            assertEquals(before, SeatedDescriptor.heldNow)
        }

    @Test
    fun theShutIsHeardByThePeerWhileTheLoopStillHoldsTheDescriptor() {
        var peer = -1
        val descriptor = socketOf { peer = it }
        descriptor.shut(LastWord.End)
        assertEquals(0, ByteArray(1).usePinned { read(peer, it.addressOf(0), 1.convert()) }.toInt(), "the end of the stream")
        descriptor.leave(OffThePoller(0))
        close(peer)
    }

    @Test
    fun aWakeWhoseCountIsFullIsMadeAllTheSame() {
        val wakes = openWakeDescriptor()
        memScoped {
            val count = alloc<ULongVar>()
            count.value = ULong.MAX_VALUE - 1uL
            assertEquals(8, write(wakes.fd, count.ptr, 8.convert()).toInt())
            wakes.wake()
            assertEquals(8, read(wakes.fd, count.ptr, 8.convert()).toInt())
            assertEquals(1uL, count.value, "the count was taken back, and the wake is in the new one")
        }
        wakes.close()
    }
}
