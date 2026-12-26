@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.posix.AF_UNIX
import platform.posix.EAGAIN
import platform.posix.EBADF
import platform.posix.EPERM
import platform.posix.O_RDONLY
import platform.posix.SOCK_NONBLOCK
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.dup
import platform.posix.errno
import platform.posix.open
import platform.posix.read
import platform.posix.socketpair
import platform.posix.write
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What epoll does under the loop's poller seam, each case forced in order: no sleep stands in for an event. */
class EpollSeatPollerTests {
    private val poller = SeatPoller()
    private val ready = ReadyTokens(16)
    private val pairs = ArrayList<IntArray>()

    @AfterTest
    fun tidy() {
        for (p in pairs) {
            close(p[0])
            close(p[1])
        }
        poller.close()
    }

    /** A connected, non-blocking socket pair: write to [1] to make [0] readable; fill [0]'s send buffer to make it unwritable. */
    private fun pair(): IntArray {
        val ends = IntArray(2)
        check(ends.usePinned { socketpair(AF_UNIX, SOCK_STREAM or SOCK_NONBLOCK, 0, it.addressOf(0)) } == 0)
        pairs += ends
        return ends
    }

    private fun refOf(fd: Int) = socketRefOf { PollHandle.Descriptor(fd) }

    private fun put(fd: Int) {
        val one = byteArrayOf(1)
        one.usePinned { write(fd, it.addressOf(0), 1.convert()) }
    }

    /** Writes until the socket has no room: what makes it not writable. */
    private fun fill(fd: Int) {
        val chunk = ByteArray(65536)
        chunk.usePinned {
            while (write(fd, it.addressOf(0), chunk.size.convert()) > 0) Unit
        }
        assertEquals(EAGAIN, errno)
    }

    private fun drain(fd: Int) {
        val chunk = ByteArray(65536)
        chunk.usePinned {
            while (read(fd, it.addressOf(0), chunk.size.convert()) > 0) Unit
        }
    }

    private fun now(): Nanos = Nanos(monotonicNanos())

    @Test
    fun aReadableDescriptorIsReportedAsItsTokenWithTheReadBit() {
        val p = pair()
        poller.seat(refOf(p[0]), Ops.READ, 7)
        put(p[1])
        assertSame(WakeCause.Readable, poller.await(NextDue.None, ready, now()))
        assertEquals(1, ready.count)
        assertEquals(7, ready.tokenAt(0))
        assertEquals(Ops.READ, ready.opsAt(0))
    }

    @Test
    fun aWakeFromAnotherThreadEndsAnUnboundedWaitAndNoDescriptorIsReported() {
        val waker = LoopThread("epoll-waker") { poller.wake() }
        // The wake may come before the wait: the eventfd holds it, so the wait returns at once either way.
        waker.start()
        assertSame(WakeCause.Woken, poller.await(NextDue.None, ready, now()))
        assertEquals(0, ready.count)
    }

    @Test
    fun aDeadlineEndsTheWaitNoEarlierThanItsTime() {
        val began = now()
        val due = Nanos(began.value + 5_000_000L)
        assertSame(WakeCause.Deadline, poller.await(NextDue.at(due.value), ready, began))
        assertTrue(monotonicNanos() >= due.value, "the wait ended before its deadline")
    }

    @Test
    fun aDeadlineAlreadyPassedChecksTheDescriptorsAndReturnsAtOnce() {
        val p = pair()
        poller.seat(refOf(p[0]), Ops.READ, 1)
        put(p[1])
        val at = now()
        assertSame(WakeCause.Readable, poller.await(NextDue.at(at.value - 1), ready, at))
        assertEquals(1, ready.count)
    }

    @Test
    fun aWriteOnlyInterestIsReportedWhileThereIsRoomAndNotWhileTheSocketIsFull() {
        val p = pair()
        fill(p[0])
        val key = poller.seat(refOf(p[0]), Ops.WRITE, 3)
        // Full: nothing is writable, and a readable peer is not asked about.
        put(p[1])
        assertSame(WakeCause.Deadline, poller.await(NextDue.at(now().value), ready, now()))
        assertEquals(0, ready.count)
        drain(p[1])
        assertSame(WakeCause.Writable, poller.await(NextDue.None, ready, now()))
        assertEquals(Ops.WRITE, ready.opsAt(0))
        key.interest = Ops.READ
        assertEquals(Ops.READ, key.interest)
    }

    @Test
    fun anInterestOfNoneReportsNothingEvenWhenTheDescriptorIsReadyAndComesBackWhenSet() {
        val p = pair()
        val key = poller.seat(refOf(p[0]), Ops.READ, 4)
        put(p[1])
        key.interest = 0
        assertSame(WakeCause.Deadline, poller.await(NextDue.at(now().value), ready, now()))
        assertEquals(0, ready.count)
        key.interest = Ops.READ
        assertSame(WakeCause.Readable, poller.await(NextDue.None, ready, now()))
        assertEquals(4, ready.tokenAt(0))
    }

    @Test
    fun aHangUpIsReportedAsTheOpsTheSeatAskedFor() {
        val p = pair()
        poller.seat(refOf(p[0]), Ops.READ, 5)
        close(p[1])
        p[1] = -1
        assertSame(WakeCause.Readable, poller.await(NextDue.None, ready, now()))
        assertEquals(Ops.READ, ready.opsAt(0))
    }

    @Test
    fun anUnseatedTokenIsNotReportedAndItsKeyReadsInvalid() {
        val p = pair()
        val key = poller.seat(refOf(p[0]), Ops.READ, 6)
        assertSame(SeatStanding.Seated, key.standing())
        assertEquals(6, poller.unseat(key))
        assertSame(SeatStanding.Gone, key.standing())
        put(p[1])
        assertSame(WakeCause.Deadline, poller.await(NextDue.at(now().value), ready, now()))
        assertEquals(0, ready.count)
    }

    @Test
    fun aDescriptorClosedUnderThePollerLeavesAKeyThatReadsInvalidOnItsNextChange() {
        val p = pair()
        val key = poller.seat(refOf(p[0]), Ops.READ, 8)
        close(p[0])
        p[0] = -1
        key.interest = Ops.READ or Ops.WRITE
        assertEquals(EBADF, assertIs<EpollFailure>(assertIs<SeatStanding.Refused>(key.standing()).failure).errno)
    }

    @Test
    fun aSocketNoPollerWatchesIsSeatedAsAClosedOne() {
        val key = poller.seat(notPolledRef(), Ops.READ, 2)
        assertSame(SeatStanding.Gone, key.standing())
    }

    @Test
    fun aClosedPollerIgnoresAWakeAndAGivenSecondClose() {
        poller.close()
        poller.wake()
        poller.close()
    }

    @Test
    fun theSeventyFirstTokenGrowsTheTables() {
        val p = pair()
        poller.seat(refOf(p[0]), Ops.READ, 200)
        put(p[1])
        assertSame(WakeCause.Readable, poller.await(NextDue.None, ready, now()))
        assertEquals(200, ready.tokenAt(0))
    }

    /** Closes [a]'s first end under the poller and makes the next pair, which takes the number just freed. */
    private fun closeAndReuse(a: IntArray): IntArray {
        val freed = a[0]
        close(a[0])
        a[0] = -1
        val b = pair()
        assertEquals(freed, b[0], "the kernel gives the lowest free number, which is the one just closed")
        return b
    }

    @Test
    fun unseatingAKeyWhoseDescriptorWasClosedAndReusedLeavesTheSocketThatHoldsTheNumberSeated() {
        val a = pair()
        val stale = poller.seat(refOf(a[0]), Ops.READ, 1)
        val b = closeAndReuse(a)
        poller.seat(refOf(b[0]), Ops.READ, 2)
        poller.unseat(stale)
        put(b[1])
        // A wait with a deadline that has passed returns what is ready now, with no sleep.
        assertSame(WakeCause.Readable, poller.await(NextDue.at(now().value), ready, now()))
        assertEquals(1, ready.count)
        assertEquals(2, ready.tokenAt(0))
    }

    @Test
    fun changingTheInterestOfAKeyWhoseDescriptorWasClosedAndReusedReadsInvalidAndLeavesTheOtherSeatAlone() {
        val a = pair()
        val stale = poller.seat(refOf(a[0]), Ops.READ, 1)
        val b = closeAndReuse(a)
        poller.seat(refOf(b[0]), Ops.READ, 2)
        stale.interest = Ops.READ or Ops.WRITE
        assertSame(SeatStanding.Gone, stale.standing())
        put(b[1])
        assertSame(WakeCause.Readable, poller.await(NextDue.at(now().value), ready, now()))
        assertEquals(1, ready.count)
        assertEquals(2, ready.tokenAt(0))
        assertEquals(Ops.READ, ready.opsAt(0), "the socket that holds the number asked for reads only")
    }

    @Test
    fun removingATokenWhoseDescriptorWasClosedAndReusedLeavesTheSocketThatHoldsTheNumberSeated() {
        val a = pair()
        assertSame(PollerAnswer.Taken, poller.add(refOf(a[0]), 1))
        val b = closeAndReuse(a)
        assertSame(PollerAnswer.Taken, poller.add(refOf(b[0]), 2))
        poller.remove(1)
        put(b[1])
        assertSame(WakeCause.Readable, poller.await(NextDue.at(now().value), ready, now()))
        assertEquals(2, ready.tokenAt(0))
    }

    @Test
    fun aTokenWhoseDescriptorWasClosedAndReusedTakesNoInterestAndLeavesTheOtherSocketsAlone() {
        val a = pair()
        assertSame(PollerAnswer.Taken, poller.add(refOf(a[0]), 1))
        val b = closeAndReuse(a)
        assertSame(PollerAnswer.Taken, poller.add(refOf(b[0]), 2))
        assertIs<PollerAnswer.Refused>(poller.interest(1, WriteInterest.Wanted))
        put(b[1])
        assertSame(WakeCause.Readable, poller.await(NextDue.at(now().value), ready, now()))
        assertEquals(1, ready.count)
        assertEquals(2, ready.tokenAt(0))
        assertEquals(Ops.READ, ready.opsAt(0), "the socket that holds the number asked for reads only")
    }

    @Test
    fun aDescriptorThatIsClosedIsRefusedAndTheOthersAreWatched() {
        val a = pair()
        poller.unseat(poller.seat(refOf(a[0]), Ops.READ, 1))
        val b = pair()
        close(a[0])
        val refused = assertIs<PollerAnswer.Refused>(poller.add(refOf(a[0]), 1))
        assertEquals(EBADF, assertIs<EpollFailure>(refused.failure).errno)
        assertSame(PollerAnswer.Taken, poller.interest(1, WriteInterest.Wanted), "a token that was refused is not watched")
        assertSame(PollerAnswer.Taken, poller.add(refOf(b[0]), 1))
        put(b[1])
        assertSame(WakeCause.Readable, poller.await(NextDue.at(now().value), ready, now()))
        assertEquals(1, ready.tokenAt(0))
    }

    @Test
    fun everyWakeEndsOneWaitThoughNobodyReadsTheCount() {
        repeat(3) {
            poller.wake()
            assertSame(WakeCause.Woken, poller.await(NextDue.None, ready, now()))
        }
        // None is owed any more: the wait ends at its deadline.
        assertSame(WakeCause.Deadline, poller.await(NextDue.at(now().value), ready, now()))
    }

    @Test
    fun aKindOfDescriptorThatCannotBeWaitedForIsRefusedWithTheKernelsWord() {
        val file = open("/proc/self/exe", O_RDONLY)
        val key = poller.seat(refOf(file), Ops.READ, 1)
        close(file)
        assertEquals(EPERM, assertIs<EpollFailure>(assertIs<SeatStanding.Refused>(key.standing()).failure).errno)
        assertEquals(1, poller.unseat(key), "a refused seat ends like any other")
    }

    @Test
    fun aSocketThatLeftIsNotReportedThoughACopyOfItLives() {
        val p = pair()
        val descriptor = SeatedDescriptor(dup(p[0]))
        val copy = dup(p[0])
        val key = poller.seat(descriptor.ref, Ops.READ, 1)
        put(p[1])
        assertEquals(1, poller.unseat(key))
        descriptor.shut(LastWord.End)
        descriptor.leave(OffThePoller(1))
        assertSame(WakeCause.Deadline, poller.await(NextDue.at(now().value), ready, now()))
        close(copy)
    }

    @Test
    fun aDescriptorThatWasShutIsNotSeatedAnyMore() {
        val descriptor = SeatedDescriptor(dup(pair()[0]))
        descriptor.shut(LastWord.End)
        assertSame(SeatStanding.Gone, poller.seat(descriptor.ref, Ops.READ, 1).standing())
        descriptor.leave(OffThePoller(1))
    }

    @Test
    fun aWaitCountedInMillisecondsIsNeverShorterThanAsked() {
        assertEquals(-1, wholeMillis(NO_END))
        assertEquals(0, wholeMillis(0))
        assertEquals(1, wholeMillis(1))
        assertEquals(1, wholeMillis(1_000_000))
        assertEquals(2, wholeMillis(1_000_001))
        assertEquals(Int.MAX_VALUE, wholeMillis(Long.MAX_VALUE))
    }
}
