@file:OptIn(InternalSocketApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.datagram.Flush
import com.ditchoom.transport.datagram.LinkUnfinished
import com.ditchoom.transport.datagram.OwnedUdp
import com.ditchoom.transport.datagram.PeerNotSent
import com.ditchoom.transport.datagram.SocketGone
import com.ditchoom.transport.datagram.UdpBody
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A suspending close waits for the socket to be gone, never past its limit: each order forced, on a clock the test moves. */
class SocketGoneTests {
    /** A body whose socket somebody else still holds after `closeSockets` returned, until the test tells [gone]. */
    private class HeldSocket : UdpBody {
        val gone = SocketGone()

        override fun flushQueued(): Flush = Flush.Drained

        override fun queuedNow(): List<PeerNotSent> = emptyList()

        override fun discardQueued() = Unit

        override fun closeSockets(): Failure? = null

        override val isGone: Boolean get() = gone.isGone

        override suspend fun awaitGone() = gone.await()
    }

    /** A [HeldSocket] whose one datagram the system takes only once the test says so. */
    private class FullSocket(
        private val held: HeldSocket = HeldSocket(),
    ) : UdpBody by held {
        val gone get() = held.gone
        var room = Flush.Waiting as Flush

        override fun flushQueued(): Flush = room

        override fun queuedNow() = if (room == Flush.Drained) emptyList() else listOf(PeerNotSent(PeerKey.Unknown, 1))
    }

    private val clock = LinkTestClock()
    private val socket = HeldSocket()
    private val owned = OwnedUdp(socket, LinkNames.next("udp"), OnThrow.Cut, clock)

    private fun assertHeldAtTheLimit(report: ShutdownReport) {
        val left = assertIs<LinkUnfinished>(assertIs<ShutdownReport.Incomplete>(report).unfinished.single())
        assertSame(UnfinishedWhy.LimitReached, left.why)
        assertEquals(0, left.notSent)
    }

    @Test
    fun eachCloseReturnsOnceTheSocketIsGone() =
        runTest {
            for (how in listOf(Shutdown.Graceful(5.seconds), Shutdown.Immediate)) {
                val socket = HeldSocket()
                val owned = OwnedUdp(socket, LinkNames.next("udp"), OnThrow.Cut, clock)
                val closing = async(start = CoroutineStart.UNDISPATCHED) { owned.closeAlone(how) }
                testScheduler.runCurrent()
                assertFalse(closing.isCompleted, "$how returned while the socket was held")
                socket.gone.tell()
                assertSame(ShutdownReport.Clean.Confirmed, closing.await(), "$how")
            }
        }

    @Test
    fun aSocketThatIsHeldEndsTheWaitAtTheLimitAndIsReported() =
        runTest {
            val closing = async(start = CoroutineStart.UNDISPATCHED) { owned.closeAlone(Shutdown.Graceful(5.seconds)) }
            clock.awaitSleeperUntil(5.seconds)
            clock.advance(5.seconds)
            assertHeldAtTheLimit(closing.await())
        }

    @Test
    fun anImmediateCloseWaitsAsLongAsAGracefulOneWouldByDefault() =
        runTest {
            val limit = Shutdown.Graceful().within
            val closing = async(start = CoroutineStart.UNDISPATCHED) { owned.closeAlone(Shutdown.Immediate) }
            clock.awaitSleeperUntil(limit)
            clock.advance(limit)
            assertHeldAtTheLimit(closing.await())
        }

    /** The system takes real time to let go; an app's own test runs on virtual time, where a limit on it would be over at once. */
    @Test
    fun theWaitIsRealUnderATestsVirtualTime() =
        runTest {
            val owned = OwnedUdp(socket, LinkNames.next("udp"), OnThrow.Cut, Clocks.System.monotonic)
            val closing = async(start = CoroutineStart.UNDISPATCHED) { owned.closeAlone(Shutdown.Graceful(1.hours)) }
            // On virtual time this delay outlasts the limit; on real time it is nothing.
            delay(2.hours)
            assertFalse(closing.isCompleted, "the limit ran on the test's virtual time")
            socket.gone.tell()
            assertSame(ShutdownReport.Clean.Confirmed, closing.await())
        }

    /** The clock does not start at zero, where a limit that wraps would look like a late one. */
    @Test
    fun withoutALimitItSendsWhatIsQueuedAndWaits() =
        runTest {
            clock.advance(1.seconds)
            val socket = FullSocket()
            val owned = OwnedUdp(socket, LinkNames.next("udp"), OnThrow.Cut, clock)
            val closing = async(start = CoroutineStart.UNDISPATCHED) { owned.closeAlone(Shutdown.Graceful(Duration.INFINITE)) }
            clock.awaitSleeperUntil(1.seconds + 1.milliseconds)
            socket.room = Flush.Drained
            clock.advance(1.milliseconds)
            clock.awaitSleeperUntil(Duration.INFINITE)
            assertFalse(closing.isCompleted, "it returned while the socket was held")
            socket.gone.tell()
            assertEquals(1, assertIs<ShutdownReport.Clean.HandedOver>(closing.await(), "its queued datagram was handed over").connections)
        }

    @Test
    fun aCloseAfterAPlainOneWaitsToo() =
        runTest {
            owned.closeNow()
            val closing = async(start = CoroutineStart.UNDISPATCHED) { owned.closeAlone(Shutdown.Graceful(5.seconds)) }
            testScheduler.runCurrent()
            assertFalse(closing.isCompleted, "it returned while the socket was held")
            socket.gone.tell()
            assertSame(ShutdownReport.Clean.Confirmed, closing.await())
        }
}
