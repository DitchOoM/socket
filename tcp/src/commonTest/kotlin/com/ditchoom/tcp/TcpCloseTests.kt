@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.queue
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.transport.Counted
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The rules of `close(within)` and `abort()`, on a hand clock and a peer that the test holds: a peer that never reads is a fake whose sends
 * are stalled, so nothing here depends on how fast the machine is. Each test is red without its rule.
 */
class TcpCloseTests {
    private class Rig(
        val clock: HandClock = HandClock(),
    ) {
        val peer = FakeTcpConnection(Deadline.UntilClosed, Deadline.UntilClosed, clock.config().clocks)
        val connection = peer.connection

        /** A message the peer never takes: what is written stays owed. */
        fun TestScope.writeToAPeerThatNeverReads() {
            peer.stallSends()
            backgroundScope.launch { connection.queue(1, TcpOwnerTests.Blob(1_000)) }
            runCurrent()
        }
    }

    @Test
    fun aPeerThatNeverReadsHoldsCloseWithNoLimitAndDoesNotHoldCloseWithALimit() =
        runTest {
            val rig = Rig()
            with(rig) { writeToAPeerThatNeverReads() }
            val unlimited = async { rig.connection.close(Duration.INFINITE) }
            runCurrent()
            rig.clock.advance(1000.hours)
            runCurrent()
            assertFalse(unlimited.isCompleted, "no limit: time passing does not end it")
            rig.peer.resumeSends()
            runCurrent()
            assertSame(ShutdownReport.Clean.Confirmed, unlimited.await(), "what was written went out")

            val limited = Rig()
            with(limited) { writeToAPeerThatNeverReads() }
            val closing = async { limited.connection.close(5.seconds) }
            runCurrent()
            assertFalse(closing.isCompleted)
            limited.clock.advance(5.seconds)
            runCurrent()
            val report = assertIs<ShutdownReport.Incomplete>(closing.await())
            assertSame(UnfinishedWhy.LimitReached, report.unfinished.single().why)
        }

    @Test
    fun aPeerThatIsGoneEndsCloseWithNoLimit() =
        runTest {
            val rig = Rig()
            with(rig) { writeToAPeerThatNeverReads() }
            val closing = async { rig.connection.close(Duration.INFINITE) }
            runCurrent()
            assertFalse(closing.isCompleted)
            rig.peer.reset()
            rig.peer.resumeSends()
            runCurrent()
            // The connection is over, so nothing more is waited for: the report comes with no clock moved, and says the peer is gone.
            val report = assertIs<ShutdownReport.Incomplete>(closing.await(), "a peer that reset is never a clean end")
            val entry = assertIs<TcpUnfinished>(report.unfinished.single())
            assertIs<End.PeerReset>(assertIs<UnfinishedWhy.PeerGone>(entry.why).end)
            assertEquals(1_000L, entry.notSent.inWholeBytes, "what the peer never took is still owed")
            assertIs<TcpConnectionLife.Ended>(rig.connection.life())
        }

    /** An engine of the fake's kind that answers [delivery] for what it handed over. */
    private class Says(
        val delivery: ArrivalAtClose,
        clock: HandClock,
    ) : FakeTcpConnection(Deadline.UntilClosed, Deadline.UntilClosed, clock.config().clocks) {
        override fun arrivalAtClose(): ArrivalAtClose = delivery
    }

    @Test
    fun anEngineThatCannotTellWhatArrivedNeverSaysConfirmed() =
        runTest {
            val engine = Says(ArrivalAtClose.Unseen, HandClock())
            engine.connection.write { writeText("last words") }.let { }
            val report = engine.connection.close(Duration.INFINITE)
            assertEquals(1, assertIs<ShutdownReport.Clean.HandedOver>(report, "cannot tell is not Confirmed").connections)
        }

    @Test
    fun anEngineThatSawEverythingArriveSaysConfirmed() =
        runTest {
            val engine = Says(ArrivalAtClose.All, HandClock())
            engine.connection.write { writeText("last words") }.let { }
            assertSame(ShutdownReport.Clean.Confirmed, engine.connection.close(Duration.INFINITE))
        }

    @Test
    fun anEngineThatKnowsWhatIsMissingSaysHowMuchAtAGracefulEnd() =
        runTest {
            val engine = Says(ArrivalAtClose.Missing(Counted.Known(5.bytes)), HandClock())
            engine.connection.write { writeText("last words") }.let { }
            val report = assertIs<ShutdownReport.Incomplete>(engine.connection.close(Duration.INFINITE))
            val entry = assertIs<TcpUnfinished>(report.unfinished.single())
            assertEquals(5L, assertIs<Counted.Known>(entry.sentNoAck).bytes.inWholeBytes)
        }

    @Test
    fun aPeerGoneOverAnEngineThatCannotTellCountsWhatWasOwedAndSaysTheAcksAreNotVisible() =
        runTest {
            val clock = HandClock()
            val engine = Says(ArrivalAtClose.Unseen, clock)
            engine.stallSends()
            backgroundScope.launch { engine.connection.queue(1, TcpOwnerTests.Blob(1_000)) }
            runCurrent()
            val closing = async { engine.connection.close(Duration.INFINITE) }
            runCurrent()
            engine.reset()
            engine.resumeSends()
            runCurrent()
            val report = assertIs<ShutdownReport.Incomplete>(closing.await())
            val entry = assertIs<TcpUnfinished>(report.unfinished.single())
            assertIs<End.PeerReset>(assertIs<UnfinishedWhy.PeerGone>(entry.why).end)
            assertEquals(1_000L, entry.notSent.inWholeBytes)
            assertSame(Counted.NotVisible, entry.sentNoAck)
        }
}
