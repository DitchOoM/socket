@file:OptIn(
    ExperimentalAtomicApi::class,
    InternalSocketApi::class,
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramSlots
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.ScopeState
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.datagram.LinkUnfinished
import com.ditchoom.transport.datagram.close
import com.ditchoom.transport.datagram.runBlock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The datagram link on its owner, on a virtual network and a hand-moved clock: no real socket, no timing threshold, no loop of
 * repeats. What waits for something waits for a fact (the gate's first blocked pass, a result), never for time.
 */
class LinkOwnerTests {
    private val clock = LinkTestClock()
    private val config = clock.config().withBufferFactory(BufferFactory.Default).leaked()
    private val net = VirtualDatagramNet(BufferFactory.Default)

    // Linear memory (wasm) is not garbage collected: the buffers the net's peer links took are given back when the test ends.
    @AfterTest
    fun closeTheNet() = net.close()

    private fun end(n: Int) = PeerKey.v4(4000 + n, 0x7F000001L)

    private fun local(n: Int) = BindTo.loopback(Port(4000 + n))

    private fun payload(text: String): PlatformBuffer = BufferFactory.Default.wrap(text.encodeToByteArray())

    private suspend fun ConnectionScope.open(
        engine: VirtualEngine,
        n: Int,
        onThrow: OnThrow = this.onThrow,
    ): com.ditchoom.udp.DatagramLinkHandle = assertNotNull(okOf(openDatagramLinkOn(engine, local(n), LinkPeer.Any, config, onThrow)))

    private fun <T> okOf(outcome: Outcome<T, Failure>): T? = outcome.fold({ it }, { null })

    private fun failureOf(outcome: Outcome<*, *>): Failure = outcome.fold({ error("expected a failure, got $it") }, { it })

    /** A datagram that went to the system is never seen arriving: the end of its link is `HandedOver`, counted per link that sent, never Confirmed. */
    private fun assertHandedOverOf(
        links: Int,
        report: ShutdownReport,
        why: String,
    ) = assertEquals(links, assertIs<ShutdownReport.Clean.HandedOver>(report, why).connections, why)

    @Test
    fun anOwnerThatEndsSeveralLinksEndsEachAndSaysWhatEachLeftQueuedPerPeer() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val a = owner.open(engine, 1)
            val b = owner.open(engine, 2)
            val c = owner.open(engine, 3)
            engine.links.forEach { it.blocked = true }
            // a: 3 datagrams to peer 8 and 2 to peer 9; b: 1; c: nothing
            repeat(3) { assertEquals(Queued.Taken, a.queue(end(8), payload("a8"))) }
            repeat(2) { assertEquals(Queued.Taken, a.queue(end(9), payload("a9"))) }
            assertEquals(Queued.Taken, b.queue(end(8), payload("b8")))
            val report = assertIs<ShutdownReport.Incomplete>(owner.shutdown(Shutdown.Immediate))
            val byLink = report.unfinished.map { assertIs<LinkUnfinished>(it) }.associateBy { it.at }
            assertEquals(2, byLink.size, "c left nothing: it is not listed")
            val first = byLink.getValue(a.at)
            assertEquals(5, first.notSent)
            assertEquals(mapOf(end(8) to 3, end(9) to 2), first.perPeer.associate { it.peer to it.notSent })
            assertSame(UnfinishedWhy.Immediate, first.why)
            assertEquals(1, byLink.getValue(b.at).notSent)
            assertTrue(engine.links.all { it.inner.isClosed }, "every link of the owner is closed")
            assertEquals(Queued.Closed, a.queue(end(8), payload("late")), "a call after the end is refused, not queued")
            assertTrue(owner.state is ScopeState.Ended)
        }

    @Test
    fun aGracefulEndSendsWhatIsQueuedFirstAndLeavesNothing() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val a = owner.open(engine, 1)
            val b = owner.open(engine, 2)
            assertEquals(Queued.Taken, a.queue(end(2), payload("hello")))
            assertEquals(Queued.Taken, a.queue(end(2), payload("world")))
            assertHandedOverOf(1, owner.shutdown(Shutdown.Graceful(5.seconds)), "a sent two datagrams, b sent none")
            assertEquals(2, engine.links[0].sendsTaken.load(), "both left before the socket closed")
            assertEquals(2, net.takenCount)
            assertTrue(b.owned.isEnded && a.owned.isEnded)
        }

    @Test
    fun aGracefulEndWaitsForTheSocketAndFinishesWhenItTakesWritesAgainBeforeTheLimit() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val a = owner.open(engine, 1)
            val b = owner.open(engine, 2)
            engine.links[0].blocked = true
            assertEquals(Queued.Taken, a.queue(end(2), payload("one")))
            val report = async(start = CoroutineStart.UNDISPATCHED) { owner.shutdown(Shutdown.Graceful(5.seconds)) }
            engine.links[0].firstBlocked.await()
            // The end retries on its own timer, on the owner's clock: wait until it sleeps, then the socket takes writes again.
            clock.awaitSleeperUntil(1.milliseconds)
            engine.links[0].blocked = false
            clock.advance(1.milliseconds)
            assertHandedOverOf(1, report.await(), "a sent one datagram, b none")
            assertEquals(1, engine.links[0].sendsTaken.load())
            assertTrue(b.owned.isEnded)
        }

    @Test
    fun aGracefulEndThatTheSocketNeverTakesIsCutAtTheLimitAndSaysLimitReached() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val a = owner.open(engine, 1)
            engine.links[0].blocked = true
            repeat(4) { assertEquals(Queued.Taken, a.queue(end(2), payload("x"))) }
            val report = async(start = CoroutineStart.UNDISPATCHED) { owner.shutdown(Shutdown.Graceful(5.seconds)) }
            engine.links[0].firstBlocked.await()
            clock.advance(5.seconds)
            val left = assertIs<LinkUnfinished>(assertIs<ShutdownReport.Incomplete>(report.await()).unfinished.single())
            assertSame(UnfinishedWhy.LimitReached, left.why)
            assertEquals(4, left.notSent)
        }

    @Test
    fun anEndTheAppAsksTwiceOrAtTheSameTimeAsTheOwnersTellsTheFirstOnesReportAgain() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val a = owner.open(engine, 1)
            engine.links[0].blocked = true
            assertEquals(Queued.Taken, a.queue(end(2), payload("x")))
            val first = assertIs<ShutdownReport.Incomplete>(a.close(Shutdown.Immediate))
            assertEquals(1, assertIs<LinkUnfinished>(first.unfinished.single()).notSent)
            assertSame(first, a.close(Shutdown.Immediate), "a second end: the first one's report again, no claim of its own")
            assertSame(first, a.close(Shutdown.Graceful()))
            assertSame(
                ShutdownReport.Clean.Confirmed,
                owner.shutdown(),
                "it left the owner when it ended: the owner has nothing left to end",
            )
            assertEquals(1, engine.links[0].closes, "the socket was closed once")
        }

    @Test
    fun aLinkThatEndedOnItsOwnLeavesItsOwnerAndTheOwnerDoesNotCountIt() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val a = owner.open(engine, 1)
            val b = owner.open(engine, 2)
            assertSame(ShutdownReport.Clean.Confirmed, a.close())
            engine.links[1].blocked = true
            assertEquals(Queued.Taken, b.queue(end(1), payload("x")))
            val report = assertIs<ShutdownReport.Incomplete>(owner.shutdown(Shutdown.Immediate))
            assertEquals(b.at, report.unfinished.single().at)
            assertEquals(1, engine.links[0].closes)
        }

    @Test
    fun aThrowOutOfOneLinksBlockEndsOnlyThatLink() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val survivor = owner.open(engine, 1)
            val boom = IllegalStateException("boom")
            val thrown =
                assertFailsWith<IllegalStateException> {
                    // The block form on the owner, over the virtual engine.
                    val link = owner.open(engine, 2)
                    engine.links[1].blocked = true
                    assertEquals(Queued.Taken, link.queue(end(1), payload("lost")))
                    link.owned.runBlock(link) { throw boom }
                }
            assertSame(boom, thrown)
            assertTrue(engine.links[1].inner.isClosed, "the link whose block threw is cut")
            assertFalse(engine.links[0].inner.isClosed, "the other link goes on")
            assertEquals(Queued.Taken, survivor.queue(end(2), payload("still")))
            assertTrue(owner.state is ScopeState.Open)
            assertHandedOverOf(1, owner.shutdown(), "the survivor sent its queued datagram at the end")
        }

    @Test
    fun aThrowThatFinishesSendsWhatWasQueuedBeforeTheCloseAndAThrowThatCutsDropsIt() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val finishing = owner.open(engine, 1, OnThrow.Finish)
            val cutting = owner.open(engine, 2, OnThrow.Cut)
            net.link(end(7)) // a peer to take what is sent
            assertEquals(Queued.Taken, finishing.queue(end(7), payload("kept")))
            assertEquals(Queued.Taken, cutting.queue(end(7), payload("dropped")))
            assertFailsWith<IllegalStateException> { finishing.owned.runBlock(finishing) { error("x") } }
            assertFailsWith<IllegalStateException> { cutting.owned.runBlock(cutting) { error("y") } }
            assertEquals(1, engine.links[0].sendsTaken.load())
            assertEquals(0, engine.links[1].sendsTaken.load())
        }

    @Test
    fun aThrowThatFinishesGivesUpAtTheGracefulLimitOnTheConfigsClockWhenTheSocketNeverTakesTheQueue() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val finishing = owner.open(engine, 1, OnThrow.Finish)
            engine.links[0].blocked = true
            assertEquals(Queued.Taken, finishing.queue(end(7), payload("stuck")))
            // Its own scope: an uncancellable end that never finishes must fail the assertions below, not hold the test open.
            val thrown =
                CoroutineScope(Job() + StandardTestDispatcher(testScheduler)).async(start = CoroutineStart.UNDISPATCHED) {
                    assertFailsWith<IllegalStateException> { finishing.owned.runBlock(finishing) { error("x") } }
                }
            engine.links[0].firstBlocked.await()
            // Uncancellable and the socket never takes the queue: only the limit, sleeping on the config's clock, ends it.
            testScheduler.advanceUntilIdle()
            assertFalse(thrown.isCompleted, "nothing but the limit can end it")
            clock.advance(Shutdown.Graceful().within)
            testScheduler.advanceUntilIdle()
            assertTrue(thrown.isCompleted, "the limit on the config's clock ended the uncancellable end")
            thrown.await()
            assertTrue(finishing.owned.isEnded)
            assertTrue(engine.links[0].inner.isClosed)
        }

    @Test
    fun anOpenOnAnOwnerThatEndedIsRefusedBeforeAnySocketIsOpened() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            assertSame(ShutdownReport.Clean.Confirmed, owner.shutdown())
            val refused = assertIs<ScopeEnded>(failureOf(owner.openDatagramLinkOn(engine, local(1), LinkPeer.Any, config, OnThrow.Cut)))
            assertEquals(ScopeEnd.ShutdownCalled, refused.by)
            assertEquals(0, engine.opens, "nothing was opened")
        }

    @Test
    fun anOwnerThatBeginsToEndWhileTheSocketOpensEndsTheFreshLinkAndTheOpenSaysScopeEnded() =
        runTest {
            val job = Job()
            val owner = ConnectionScope(CoroutineScope(job), config)
            // The owner's scope ends exactly between the engine's open and the owner taking the link: the second arrival order.
            val engine = VirtualEngine(net) { job.complete() }
            val refused = assertIs<ScopeEnded>(failureOf(owner.openDatagramLinkOn(engine, local(1), LinkPeer.Any, config, OnThrow.Cut)))
            assertEquals(1, engine.opens)
            assertEquals(1, engine.links[0].closes, "the fresh link was closed at once")
            assertNotNull(refused.by)
        }

    @Test
    fun theBlockFormEndsTheLinkWithTheBlockAndSendsWhatWasQueued() =
        runTest {
            val engine = VirtualEngine(net)
            net.link(end(7))
            val result =
                connectionScope(config) {
                    val handle = open(engine, 1)
                    assertEquals(Queued.Taken, handle.queue(end(7), payload("bye")))
                    handle.owned.runBlock(handle) { 42 }
                }
            assertEquals(42, result)
            assertEquals(1, engine.links[0].sendsTaken.load(), "the block's return ended the link gracefully: the queue left first")
            assertTrue(engine.links[0].inner.isClosed)
        }

    @Test
    fun theTwoWaysOfAReceiveSeeTheDatagramsTheOtherLinkSent() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val a = owner.open(engine, 1)
            val b = owner.open(engine, 2)
            assertEquals(Queued.Taken, a.queue(end(2), payload("ping")))
            a.flush()
            val got = assertIs<ReceiveResult.Got>(b.receive())
            assertEquals(1, got.count)
            assertEquals(end(1), b.inbox.peer(0))
            assertHandedOverOf(1, owner.shutdown(), "a sent a datagram")
        }

    @Test
    fun queueingReadsThePayloadWithoutConsumingIt() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val a = owner.open(engine, 1)
            val one = payload("same")
            assertEquals(Queued.Taken, a.queue(end(2), one))
            assertEquals(0, one.position(), "the cursor is where the caller left it")
            assertEquals(Queued.Taken, a.queue(end(3), one), "so the same buffer goes to the next peer")
            assertEquals(2, a.queuedCount)
            assertNotNull(owner.shutdown(Shutdown.Immediate))
        }

    @Test
    fun aNestedGroupOwnsItsLinksAndEndsThemBeforeItsParent() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val group = owner.group()
            group.open(engine, 1)
            val outer = owner.open(engine, 2)
            engine.links.forEach { it.blocked = true }
            assertEquals(Queued.Taken, outer.queue(end(1), payload("o")))
            assertSame(ShutdownReport.Clean.Confirmed, group.shutdown(Shutdown.Immediate), "the group's link had nothing queued")
            assertTrue(engine.links[0].inner.isClosed)
            assertFalse(engine.links[1].inner.isClosed, "ending a group leaves the parent's own links")
            assertEquals(1, assertIs<ShutdownReport.Incomplete>(owner.shutdown(Shutdown.Immediate)).unfinished.size)
        }

    @Test
    fun slotsOfTheLinkAreTheFactorysAndAreGivenBackAtTheEnd() =
        runTest {
            val engine = VirtualEngine(net)
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val outcome = owner.openDatagramLinkOn(engine, local(1), LinkPeer.Any, config, OnThrow.Cut, DatagramSlots.of(2, 64.bytes))
            val a = assertNotNull(okOf(outcome))
            assertEquals(Queued.Taken, a.queue(end(2), payload("a")))
            assertEquals(Queued.Taken, a.queue(end(2), payload("b")))
            assertEquals(Queued.Full, a.queue(end(2), payload("c")), "two slots are two datagrams")
            assertEquals(2, a.queuedCount)
            assertNotNull(owner.shutdown(Shutdown.Immediate))
        }
}
