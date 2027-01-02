@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.MiB
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Delivery
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The owner on fake connections. Every test forces its order: a fake's end waits until the test releases it, the clock moves
 * only when the test advances it, and the test waits for the step it needs (never a sleep, never a repeat).
 */
class ConnectionScopeTests {
    private val clock = ManualClock()

    /** The owner's ending work runs here, on the test's own scheduler: every step of an end is ordered by the test, not by threads. */
    private val endWork = StandardTestDispatcher()
    private val config = clock.config().withEndWork(endWork)
    private val log = EventLog()

    private fun fake(
        name: String,
        onThrow: OnThrow = OnThrow.Cut,
        leaves: List<Pair<String, Delivery>> = emptyList(),
        unseen: Boolean = false,
    ) = FakeOwned(name, log, onThrow, leaves, unseen)

    private fun ConnectionScope.hold(owned: FakeOwned): Placed = assertNotNull(admit(owned), "the owner is open: ${owned.at}")

    // ---- graceful and immediate -----------------------------------------------------------------------------------

    @Test
    fun theBlockReturnsItsValueOnlyAfterEverythingOnItEndedGracefully() =
        runTest(endWork) {
            val a = fake("a")
            var owner: ConnectionScope? = null
            val result =
                async(start = CoroutineStart.UNDISPATCHED) {
                    connectionScope(config) {
                        owner = this
                        hold(a)
                        42
                    }
                }
            assertEquals(ScopeEnd.BlockReturned, a.gracefulStarted.await())
            assertFalse(result.isCompleted, "the goodbye is not done, so the block's caller still waits")
            a.release.complete(Unit)
            assertEquals(42, result.await())
            assertSame(ShutdownReport.Clean.Confirmed, owner!!.awaitEnd())
            assertEquals(listOf("graceful:a"), log.all)
        }

    @Test
    fun aGracefulShutdownStartsTheNewestFirstAndNeverCutsAnything() =
        runTest(endWork) {
            val scope = ConnectionScope(CoroutineScope(Job()), config)
            val a = fake("a")
            val b = fake("b")
            val c = fake("c")
            scope.hold(a)
            scope.hold(b)
            scope.hold(c)
            val report = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown(Shutdown.Graceful(5.seconds)) }
            c.gracefulStarted.await()
            b.gracefulStarted.await()
            a.gracefulStarted.await()
            assertEquals(listOf("graceful:c", "graceful:b", "graceful:a"), log.all)
            a.release.complete(Unit)
            b.release.complete(Unit)
            c.release.complete(Unit)
            assertSame(ShutdownReport.Clean.Confirmed, report.await())
            assertEquals(listOf("graceful:c", "graceful:b", "graceful:a"), log.all, "nothing was cut")
        }

    @Test
    fun anOwnersReportIsConfirmedOnlyWhenEveryConnectionSawItsBytesArrive() =
        runTest(endWork) {
            val seen = ConnectionScope(CoroutineScope(Job()), config)
            seen.hold(fake("a"))
            seen.hold(fake("b"))
            assertSame(ShutdownReport.Clean.Confirmed, seen.shutdown(Shutdown.Immediate), "both saw everything arrive")

            val mixed = ConnectionScope(CoroutineScope(Job()), config)
            mixed.hold(fake("c"))
            mixed.hold(fake("d", unseen = true))
            mixed.hold(fake("e", unseen = true))
            val handedOver =
                assertIs<ShutdownReport.Clean.HandedOver>(mixed.shutdown(Shutdown.Immediate), "two could not say: never Confirmed")
            assertEquals(2, handedOver.connections)

            val missing = ConnectionScope(CoroutineScope(Job()), config)
            missing.hold(fake("f", unseen = true))
            missing.hold(fake("g", leaves = listOf("m" to Delivery.Undelivered.NotSent)))
            val incomplete = assertIs<ShutdownReport.Incomplete>(missing.shutdown(Shutdown.Immediate), "one is missing something")
            assertEquals(1, incomplete.unfinished.size)
            assertEquals(1, incomplete.unseen, "the one that could not say is counted beside the entry")
        }

    @Test
    fun anImmediateShutdownWaitsForNobodyAndNamesWhatDidNotArrive() =
        runTest(endWork) {
            val scope = ConnectionScope(CoroutineScope(Job()), config)
            val a =
                fake(
                    "a",
                    leaves =
                        listOf(
                            "m1" to Delivery.Undelivered.NotSent,
                            "m2" to Delivery.Undelivered.SentNoAck,
                            "m3" to Delivery.Delivered.Acked,
                        ),
                    unseen = true,
                )
            val b = fake("b")
            scope.hold(a)
            scope.hold(b)
            val report = scope.shutdown(Shutdown.Immediate)
            assertEquals(listOf("immediate:b:Immediate", "immediate:a:Immediate"), log.all)
            val incomplete = assertIs<ShutdownReport.Incomplete>(report)
            assertEquals(1, incomplete.unseen)
            val one = assertIs<FakeUnfinished>(incomplete.unfinished.single())
            assertEquals("a", one.at.name)
            assertSame(UnfinishedWhy.Immediate, one.why)
            assertEquals(
                listOf<Pair<String, Delivery>>(
                    "m1" to Delivery.Undelivered.NotSent,
                    "m2" to Delivery.Undelivered.SentNoAck,
                    "m3" to Delivery.Delivered.Acked,
                ),
                one.items,
            )
            assertEquals(ScopeEnd.ShutdownCalled, assertIs<ScopeState.Ended>(scope.state).by)
        }

    @Test
    fun theReportListsEachItemOfEachConnectionInTheWordsOfItsLayer() =
        runTest(endWork) {
            val scope = ConnectionScope(CoroutineScope(Job()), config)
            scope.hold(fake("tcp#1", leaves = listOf("w1" to Delivery.Undelivered.NotSent, "w2" to Delivery.Undelivered.NotSent)))
            scope.hold(fake("tcp#2", leaves = listOf("w3" to Delivery.Undelivered.SentNoAck)))
            scope.hold(fake("tcp#3", leaves = listOf("w4" to Delivery.Delivered.Acked)))
            val report = assertIs<ShutdownReport.Incomplete>(scope.shutdown(Shutdown.Immediate))
            val byConnection = report.unfinished.map { assertIs<FakeUnfinished>(it) }.associate { it.at.name to it.items }
            assertEquals(
                mapOf(
                    "tcp#1" to listOf<Pair<String, Delivery>>("w1" to Delivery.Undelivered.NotSent, "w2" to Delivery.Undelivered.NotSent),
                    "tcp#2" to listOf<Pair<String, Delivery>>("w3" to Delivery.Undelivered.SentNoAck),
                    "tcp#3" to listOf<Pair<String, Delivery>>("w4" to Delivery.Delivered.Acked),
                ),
                byConnection,
            )
        }

    @Test
    fun theGracefulLimitCutsWhatIsLeftAndTheReportSaysLimitReached() =
        runTest(endWork) {
            val stuck = fake("stuck", leaves = listOf("m" to Delivery.Undelivered.SentNoAck))
            val fine = fake("fine")
            // Releasing the fake does not mean the owner has taken its end yet. The clock moves only after the owner told that
            // item's end, or the limit could pass first and (rightly) cut it.
            val fineTaken = CompletableDeferred<ScopeItemEnded>()
            val watched = config.observe(Scopes.Info, Observer { if (it is ScopeItemEnded && it.item == fine.at) fineTaken.complete(it) })
            val scope = ConnectionScope(CoroutineScope(Job()), watched)
            scope.hold(stuck)
            scope.hold(fine)
            val report = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown(Shutdown.Graceful(5.seconds)) }
            fine.gracefulStarted.await()
            stuck.gracefulStarted.await()
            fine.release.complete(Unit)
            assertNull(fineTaken.await().why, "it ended in time")
            clock.advance(5.seconds)
            val (_, why) = stuck.immediateStarted.await()
            assertSame(UnfinishedWhy.LimitReached, why)
            stuck.gracefulCancelled.await()
            val incomplete = assertIs<ShutdownReport.Incomplete>(report.await())
            assertSame(UnfinishedWhy.LimitReached, incomplete.unfinished.single().why)
            assertFalse(log.all.any { it.startsWith("immediate:fine") }, "what ended in time is not cut")
        }

    @Test
    fun theOwnersEndingWorkRunsOnTheDispatcherTheConfigGives() =
        runTest(endWork) {
            val counting = CountingDispatcher(endWork)
            val scope = ConnectionScope(CoroutineScope(Job()), config.withEndWork(counting))
            val a = fake("a")
            scope.hold(a)
            val report = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown(Shutdown.Graceful(5.seconds)) }
            a.gracefulStarted.await()
            a.release.complete(Unit)
            assertSame(ShutdownReport.Clean.Confirmed, report.await())
            assertTrue(counting.dispatched > 0, "the end ran on the dispatcher the config gave, not on a thread of the library's own")
        }

    @Test
    fun anEndStillRunningWhenTheLimitPassesIsCutAndTheReportSaysLimitReached() =
        runTest(endWork) {
            val scope = ConnectionScope(CoroutineScope(Job()), config)
            val late = fake("late", leaves = listOf("m" to Delivery.Undelivered.SentNoAck))
            scope.hold(late)
            val report = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown(Shutdown.Graceful(5.seconds)) }
            late.gracefulStarted.await()
            clock.advance(5.seconds)
            val (_, why) = late.immediateStarted.await()
            assertSame(UnfinishedWhy.LimitReached, why)
            val incomplete = assertIs<ShutdownReport.Incomplete>(report.await())
            assertSame(UnfinishedWhy.LimitReached, incomplete.unfinished.single().why)
        }

    /** A graceful end that is past giving way when the limit cuts it has done the work: the immediate one would answer that nothing is left. */
    @Test
    fun whatAGracefulEndAnsweredBesideTheCutIsInTheReport() =
        runTest(endWork) {
            val scope = ConnectionScope(CoroutineScope(Job()), config)
            val ending = CompletableDeferred<Unit>()
            val left = shutdownReportOf(FakeUnfinished(Where.Link("late"), UnfinishedWhy.LimitReached, emptyList()))
            assertNotNull(
                scope.admit(
                    object : Owned {
                        override val at = Where.Link("late")
                        override val onThrow = OnThrow.Cut

                        override suspend fun endGracefully(
                            by: ScopeEnd,
                            within: Duration,
                        ): ShutdownReport {
                            ending.complete(Unit)
                            try {
                                awaitCancellation()
                            } catch (_: CancellationException) {
                                return left
                            }
                        }

                        override suspend fun endImmediately(
                            by: ScopeEnd,
                            why: UnfinishedWhy,
                        ) = ShutdownReport.Clean.Confirmed
                    },
                ),
            )
            val report = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown(Shutdown.Graceful(5.seconds)) }
            ending.await()
            clock.advance(5.seconds)
            assertEquals(
                assertIs<ShutdownReport.Incomplete>(left).unfinished,
                assertIs<ShutdownReport.Incomplete>(report.await()).unfinished,
            )
        }

    @Test
    fun whatAParentsLimitCutsInAChildSaysLimitReached() =
        runTest(endWork) {
            val parent = ConnectionScope(CoroutineScope(Job()), config)
            val stuck = fake("stuck", leaves = listOf("m" to Delivery.Undelivered.SentNoAck))
            parent.group().hold(stuck)
            val report = async(start = CoroutineStart.UNDISPATCHED) { parent.shutdown(Shutdown.Graceful(60.seconds)) }
            stuck.gracefulStarted.await()
            // The parent's limit moves nearer; the child still has the first one.
            val nearer = async(start = CoroutineStart.UNDISPATCHED) { parent.shutdown(Shutdown.Graceful(5.seconds)) }
            testScheduler.runCurrent()
            clock.advance(5.seconds)
            assertSame(UnfinishedWhy.LimitReached, assertIs<ShutdownReport.Incomplete>(report.await()).unfinished.single().why)
            assertSame(report.await(), nearer.await())
        }

    @Test
    fun aSecondShutdownIsTheSameShutdownAndAnImmediateOneOvertakesTheGracefulOne() =
        runTest(endWork) {
            val scope = ConnectionScope(CoroutineScope(Job()), config)
            val a = fake("a", leaves = listOf("m" to Delivery.Undelivered.NotSent))
            scope.hold(a)
            val first = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown(Shutdown.Graceful(60.seconds)) }
            a.gracefulStarted.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown(Shutdown.Immediate) }
            val (_, why) = a.immediateStarted.await()
            assertSame(UnfinishedWhy.Overtaken, why)
            val report = first.await()
            assertSame(report, second.await(), "one shutdown, one report")
            assertSame(report, scope.shutdown(Shutdown.Graceful()), "after the end, the same report again")
            assertSame(report, scope.awaitEnd())
            assertEquals(listOf("graceful:a", "graceful-cancelled:a", "immediate:a:Overtaken"), log.all)
        }

    // ---- cancel, throw, and the closer that outlives the block ---------------------------------------------------------

    @Test
    fun aCancelledBlockLeavesAtOnceAndTheGoodbyeIsGracefulInTheBackground() =
        runTest(endWork) {
            val a = fake("a", leaves = listOf("m" to Delivery.Undelivered.NotSent))
            val inside = CompletableDeferred<ConnectionScope>()
            val caller =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    connectionScope(config) {
                        hold(a)
                        inside.complete(this)
                        awaitCancellation()
                    }
                }
            val owner = inside.await()
            caller.cancel()
            caller.join()
            // The caller is gone while the fake's graceful end has not been released: it did not wait for it.
            assertEquals(ScopeEnd.Cancelled, a.gracefulStarted.await())
            assertTrue(owner.state is ScopeState.Ending, "the goodbye outlives the block")
            assertFalse(log.all.any { it.startsWith("immediate") }, "cancel is graceful, never a cut")
            a.release.complete(Unit)
            assertSame(ShutdownReport.Clean.Confirmed, owner.awaitEnd())
            assertEquals(ScopeEnd.Cancelled, assertIs<ScopeState.Ended>(owner.state).by)
        }

    @Test
    fun aCancelledBlocksGoodbyeStillHasItsLimit() =
        runTest(endWork) {
            val a = fake("a", leaves = listOf("m" to Delivery.Undelivered.SentNoAck))
            val inside = CompletableDeferred<ConnectionScope>()
            val caller =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    connectionScope(config, whenCancelled = Shutdown.Graceful(3.seconds)) {
                        hold(a)
                        inside.complete(this)
                        awaitCancellation()
                    }
                }
            val owner = inside.await()
            caller.cancel()
            a.gracefulStarted.await()
            clock.advance(3.seconds)
            assertSame(UnfinishedWhy.LimitReached, a.immediateStarted.await().second)
            assertIs<ShutdownReport.Incomplete>(owner.awaitEnd())
        }

    @Test
    fun aThrowInTheBlockReachesTheCallerAtOnceAndEachThingEndsAsItsOwnSettingSays() =
        runTest(endWork) {
            val cut = fake("cut", OnThrow.Cut, leaves = listOf("m" to Delivery.Undelivered.NotSent))
            val finish = fake("finish", OnThrow.Finish)
            val inside = CompletableDeferred<ConnectionScope>()
            val thrown =
                assertFailsWith<IllegalStateException> {
                    connectionScope(config) {
                        hold(cut)
                        hold(finish)
                        inside.complete(this)
                        throw IllegalStateException("boom")
                    }
                }
            assertEquals("boom", thrown.message)
            val owner = inside.await()
            assertEquals(ScopeEnd.BlockThrew, cut.immediateStarted.await().first)
            assertSame(UnfinishedWhy.Cut, cut.immediateStarted.await().second)
            assertEquals(ScopeEnd.BlockThrew, finish.gracefulStarted.await())
            assertFalse(log.all.any { it.startsWith("immediate:finish") })
            finish.release.complete(Unit)
            val report = assertIs<ShutdownReport.Incomplete>(owner.awaitEnd())
            assertEquals(
                "cut",
                report.unfinished
                    .single()
                    .at.name,
            )
            assertEquals(ScopeEnd.BlockThrew, assertIs<ScopeState.Ended>(owner.state).by)
        }

    @Test
    fun aScopeWhoseDefaultIsFinishEndsEverythingGracefullyWhenItsBlockThrows() =
        runTest(endWork) {
            val a = fake("a", OnThrow.Finish)
            val inside = CompletableDeferred<ConnectionScope>()
            assertFailsWith<IllegalStateException> {
                connectionScope(config, onThrow = OnThrow.Finish) {
                    hold(a)
                    inside.complete(this)
                    throw IllegalStateException()
                }
            }
            a.gracefulStarted.await()
            a.release.complete(Unit)
            assertSame(ShutdownReport.Clean.Confirmed, inside.await().awaitEnd())
            assertEquals(OnThrow.Finish, inside.await().onThrow)
        }

    // ---- nested scopes and groups ---------------------------------------------------------------------------------------

    @Test
    fun aChildEndsFirstAndItsEndNeverEndsItsParent() =
        runTest(endWork) {
            val outerThing = fake("outer")
            val innerThing = fake("inner")
            val outerScope = CompletableDeferred<ConnectionScope>()
            val innerScope = CompletableDeferred<ConnectionScope>()
            val parent = ConnectionScope(CoroutineScope(Job()), config)
            parent.hold(outerThing)
            val inner =
                async(start = CoroutineStart.UNDISPATCHED) {
                    parent.connectionScope {
                        innerScope.complete(this)
                        hold(innerThing)
                    }
                }
            assertEquals(ScopeEnd.BlockReturned, innerThing.gracefulStarted.await())
            innerThing.release.complete(Unit)
            inner.await()
            assertTrue(parent.state is ScopeState.Open, "a child's end never ends its parent")
            assertIs<ScopeState.Ended>(innerScope.await().state)
            assertFalse(outerThing.gracefulStarted.isCompleted)
            outerScope.complete(parent)
            val ended = async(start = CoroutineStart.UNDISPATCHED) { parent.shutdown() }
            outerThing.gracefulStarted.await()
            outerThing.release.complete(Unit)
            assertSame(ShutdownReport.Clean.Confirmed, ended.await())
        }

    @Test
    fun aParentsEndEndsEveryChildAndTheChildSeesWhy() =
        runTest(endWork) {
            val parent = ConnectionScope(CoroutineScope(Job()), config)
            val mine = fake("mine")
            val theirs = fake("theirs")
            val child = parent.group()
            child.hold(theirs)
            parent.hold(mine)
            val ended = async(start = CoroutineStart.UNDISPATCHED) { parent.shutdown(Shutdown.Graceful(5.seconds)) }
            val by = theirs.gracefulStarted.await()
            assertEquals(ScopeEnd.ParentEnded(ScopeEnd.ShutdownCalled).name, by.name)
            mine.gracefulStarted.await()
            theirs.release.complete(Unit)
            mine.release.complete(Unit)
            assertSame(ShutdownReport.Clean.Confirmed, ended.await())
            assertEquals(ScopeEnd.ParentEnded(ScopeEnd.ShutdownCalled).name, assertIs<ScopeState.Ended>(child.state).by.name)
        }

    @Test
    fun aThrowInAnInnerBlockCutsOnlyTheInnerScopeAndTheOuterGoesOn() =
        runTest(endWork) {
            val outerThing = fake("outer")
            val innerThing = fake("inner", OnThrow.Cut, leaves = listOf("m" to Delivery.Undelivered.NotSent))
            val parent = ConnectionScope(CoroutineScope(Job()), config)
            parent.hold(outerThing)
            assertFailsWith<IllegalArgumentException> {
                parent.connectionScope {
                    hold(innerThing)
                    throw IllegalArgumentException()
                }
            }
            assertEquals(ScopeEnd.BlockThrew, innerThing.immediateStarted.await().first)
            assertTrue(parent.state is ScopeState.Open)
            assertFalse(outerThing.gracefulStarted.isCompleted)
            assertFalse(outerThing.immediateStarted.isCompleted)
        }

    @Test
    fun aParentsBlockThrowingEndsItsChildrenPerTheirOwnSettings() =
        runTest(endWork) {
            val inChild = fake("child-thing", OnThrow.Cut, leaves = listOf("m" to Delivery.Undelivered.SentNoAck))
            val parentScope = CompletableDeferred<ConnectionScope>()
            assertFailsWith<IllegalStateException> {
                connectionScope(config) {
                    parentScope.complete(this)
                    group().hold(inChild)
                    throw IllegalStateException()
                }
            }
            val (by, why) = inChild.immediateStarted.await()
            assertEquals("ParentEnded(BlockThrew)", by.name)
            assertSame(UnfinishedWhy.Cut, why)
            assertIs<ShutdownReport.Incomplete>(parentScope.await().awaitEnd())
        }

    @Test
    fun anOpenOnAnEndedOwnerIsRefusedWithScopeEndedAndANestedScopeOnItStartsEnded() =
        runTest(endWork) {
            val scope = ConnectionScope(CoroutineScope(Job()), config)
            assertNull(scope.refusal())
            assertSame(ShutdownReport.Clean.Confirmed, scope.shutdown())
            val refusal = assertNotNull(scope.refusal())
            assertEquals(ScopeEnd.ShutdownCalled, refusal.by)
            assertEquals("Failure/ScopeEnded(ShutdownCalled)", refusal.toString())
            val late = fake("late")
            assertNull(scope.admit(late))
            assertEquals(ScopeEnd.ShutdownCalled, scope.refuse(late).by)
            assertEquals(listOf("immediate:late:Immediate"), log.all, "a refused connection is ended at once, and nothing waits for it")
            val nested = scope.connectionScope { refusal() }
            assertEquals("ParentEnded(ShutdownCalled)", assertNotNull(nested).by.name)
        }

    @Test
    fun anOwnerThatIsEndingRefusesNewOpensAtOnceAndKeepsTheOnesInFlight() =
        runTest(endWork) {
            val scope = ConnectionScope(CoroutineScope(Job()), config)
            val a = fake("a")
            scope.hold(a)
            val ending = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown(Shutdown.Graceful(60.seconds)) }
            a.gracefulStarted.await()
            assertEquals(ScopeEnd.ShutdownCalled, assertNotNull(scope.refusal()).by)
            assertNull(scope.admit(fake("b")))
            a.release.complete(Unit)
            assertSame(ShutdownReport.Clean.Confirmed, ending.await())
        }

    // ---- drain ------------------------------------------------------------------------------------------------------------

    @Test
    fun aDrainStartsTheOldestFirstAndSpreadsTheStartsEvenlyOverTheTime() =
        runTest(endWork) {
            val scope = ConnectionScope(CoroutineScope(Job()), config)
            val oldest = fake("oldest")
            val middle = fake("middle")
            val newest = fake("newest")
            scope.hold(oldest)
            scope.hold(middle)
            scope.hold(newest)
            val drained =
                async(start = CoroutineStart.UNDISPATCHED) { scope.drain(over = 30.seconds, each = Shutdown.Graceful(600.seconds)) }
            assertEquals(ScopeEnd.Drained, oldest.gracefulStarted.await())
            oldest.release.complete(Unit)
            assertFalse(middle.gracefulStarted.isCompleted)
            assertFalse(newest.gracefulStarted.isCompleted)
            assertNotNull(scope.refusal(), "opens are refused from the first moment of a drain")
            clock.advance(10.seconds)
            middle.gracefulStarted.await()
            middle.release.complete(Unit)
            assertFalse(newest.gracefulStarted.isCompleted)
            clock.advance(10.seconds)
            newest.gracefulStarted.await()
            assertEquals(listOf("graceful:oldest", "graceful:middle", "graceful:newest"), log.all)
            newest.release.complete(Unit)
            assertSame(ShutdownReport.Clean.Confirmed, drained.await())
        }

    @Test
    fun aDrainEndsAtMostOverPlusTheEachLimitAfterItBegan() =
        runTest(endWork) {
            val scope = ConnectionScope(CoroutineScope(Job()), config)
            val first = fake("first")
            val last = fake("last", leaves = listOf("m" to Delivery.Undelivered.SentNoAck))
            scope.hold(first)
            scope.hold(last)
            val drained = async(start = CoroutineStart.UNDISPATCHED) { scope.drain(over = 10.seconds, each = Shutdown.Graceful(5.seconds)) }
            first.gracefulStarted.await()
            first.release.complete(Unit)
            clock.advance(5.seconds)
            last.gracefulStarted.await()
            // The last one started at 5 s of the 10 s spread and never finishes: its own 5 s limit counts from its start.
            clock.advance(5.seconds)
            assertSame(UnfinishedWhy.LimitReached, last.immediateStarted.await().second)
            val report = assertIs<ShutdownReport.Incomplete>(drained.await())
            assertSame(UnfinishedWhy.LimitReached, report.unfinished.single().why)
        }

    @Test
    fun anImmediateShutdownOvertakesADrainThatHasNotReachedEveryoneYet() =
        runTest(endWork) {
            val scope = ConnectionScope(CoroutineScope(Job()), config)
            val first = fake("first")
            val last = fake("last")
            scope.hold(first)
            scope.hold(last)
            val drained =
                async(start = CoroutineStart.UNDISPATCHED) { scope.drain(over = 600.seconds, each = Shutdown.Graceful(5.seconds)) }
            first.gracefulStarted.await()
            first.release.complete(Unit)
            // The clock stands still: the last one's turn, 300 s into the drain, never comes.
            val now = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown(Shutdown.Immediate) }
            testScheduler.advanceUntilIdle()
            assertTrue(last.immediateStarted.isCompleted, "the one whose turn had not come is cut now")
            assertTrue(drained.isCompleted && now.isCompleted, "both callers have the report")
        }

    @Test
    fun whatTheOpensGaveBackIsCutWithEverythingElseWhenANearerEndOvertakesTheFirst() =
        runTest(endWork) {
            for (nearer in listOf(Shutdown.Immediate, Shutdown.Graceful(1.seconds))) {
                val scope = ConnectionScope(CoroutineScope(Job()), config)
                scope.config.releases.give { awaitCancellation() }
                val first = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown(Shutdown.Graceful(600.seconds)) }
                testScheduler.advanceUntilIdle()
                assertFalse(first.isCompleted, "a release still runs, within the limit")
                val second = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown(nearer) }
                clock.advance(1.seconds)
                testScheduler.advanceUntilIdle()
                assertTrue(first.isCompleted && second.isCompleted, "ended as $nearer says")
            }
        }

    // ---- a stored owner, its config, its facts -------------------------------------------------------------------------

    @Test
    fun theEndOfTheCoroutineScopeEndsAStoredOwnerInTheBackgroundAsWhenScopeEndsSays() =
        runTest(endWork) {
            val job = Job()
            val owner = ConnectionScope(CoroutineScope(job), config, whenScopeEnds = Shutdown.Graceful(2.seconds))
            val a = fake("a")
            owner.hold(a)
            assertTrue(owner.state is ScopeState.Open, "an owner outlives nothing until its scope ends")
            job.cancel()
            assertEquals(ScopeEnd.Cancelled, a.gracefulStarted.await())
            a.release.complete(Unit)
            assertSame(ShutdownReport.Clean.Confirmed, owner.awaitEnd())
        }

    @Test
    fun theOwnerCarriesItsConfigAndItsOnThrowToGroupsAndNestedScopesUnlessTheyNameTheirOwn() =
        runTest(endWork) {
            val other = config.withConnectTimeout(7.seconds)
            val owner = ConnectionScope(CoroutineScope(Job()), config, OnThrow.Finish)
            // Equal settings, not the same object: every owner has a Releases of its own, which ends with it.
            assertEquals(config, owner.config)
            assertNotSame(config.releases, owner.config.releases)
            val inherited = owner.group()
            assertEquals(config, inherited.config)
            assertNotSame(owner.config.releases, inherited.config.releases)
            assertEquals(OnThrow.Finish, inherited.onThrow)
            val named = owner.group(other, OnThrow.Cut)
            assertEquals(other, named.config)
            assertEquals(OnThrow.Cut, named.onThrow)
            owner.connectionScope {
                assertEquals(config, this.config)
                assertEquals(OnThrow.Finish, this.onThrow)
            }
        }

    @Test
    fun anOwnerTellsWhenItBeganAndWhatItsEndLeft() =
        runTest(endWork) {
            val recorder = Recorder(1.MiB, WhenFull.DropOldest)
            val watched = config.observe(Scopes.Info, recorder)
            val scope = ConnectionScope(CoroutineScope(Job()), watched)
            scope.hold(fake("a", leaves = listOf("m" to Delivery.Undelivered.NotSent)))
            scope.shutdown(Shutdown.Immediate)
            val facts = recorder.recording().of(Scopes).map { it.fact }
            val asked = assertIs<ScopeShutdownAsked>(facts[0])
            assertEquals(1, asked.open)
            assertEquals(ScopeEnd.ShutdownCalled, asked.by)
            val item = assertIs<ScopeItemEnded>(facts[1])
            assertEquals(1, item.unfinished)
            assertSame(UnfinishedWhy.Immediate, item.why)
            assertTrue(item.item.toString().contains("a"))
            val told = assertIs<ScopeUnfinishedTold>(facts[2])
            val account = "item=a, why=Immediate, m=Delivery.Undelivered.NotSent"
            assertTrue(told.toString().contains(account), "the fact carries the item's own account: $told")
            val ended = assertIs<ScopeShutdownEnded>(facts[3])
            assertEquals(1, ended.unfinished)
            assertTrue(asked.at.toString().startsWith("scope#"))
        }

    @Test
    fun aCleanEndIsToldAsInfoWhetherConfirmedOrHandedOverAndOnlyAMissingOneAsAWarning() =
        runTest(endWork) {
            val warned = ArrayList<Any>()
            val infos = ArrayList<Any>()
            val atWarning =
                config.observe(
                    Scopes.Warning,
                    Observer {
                        if (it is ScopeItemEnded ||
                            it is ScopeShutdownEnded
                        ) {
                            warned.add(it)
                        }
                    },
                )
            val atInfo = config.observe(Scopes.Info, Observer { if (it is ScopeItemEnded || it is ScopeShutdownEnded) infos.add(it) })

            val clean = ConnectionScope(CoroutineScope(Job()), atWarning)
            clean.hold(fake("confirmed"))
            clean.hold(fake("handed", unseen = true))
            assertIs<ShutdownReport.Clean.HandedOver>(clean.shutdown(Shutdown.Immediate))
            assertEquals(emptyList(), warned, "a normal close (Confirmed or HandedOver) is not a warning, at the item or at the owner")

            val missing = ConnectionScope(CoroutineScope(Job()), atWarning)
            missing.hold(fake("lost", leaves = listOf("m" to Delivery.Undelivered.NotSent)))
            assertIs<ShutdownReport.Incomplete>(missing.shutdown(Shutdown.Immediate))
            assertEquals(2, warned.size, "one with something missing: the item and the owner's end are warnings: $warned")

            val seenAtInfo = ConnectionScope(CoroutineScope(Job()), atInfo)
            seenAtInfo.hold(fake("handed2", unseen = true))
            seenAtInfo.shutdown(Shutdown.Immediate)
            assertEquals(2, infos.size, "a watcher at Info still hears the clean end, item and owner: $infos")
        }

    @Test
    fun aShutdownThatHangsIsToldAsStillEnding() =
        runTest(endWork) {
            val told = CompletableDeferred<ScopeStillEnding>()
            val watched = config.observe(Scopes.Warning, Observer { fact -> if (fact is ScopeStillEnding) told.complete(fact) })
            val scope = ConnectionScope(CoroutineScope(Job()), watched)
            val stuck = fake("stuck")
            scope.hold(stuck)
            val ending = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown(Shutdown.Graceful(600.seconds)) }
            stuck.gracefulStarted.await()
            clock.advance(30.seconds)
            assertEquals(30.seconds, told.await().after)
            scope.shutdown(Shutdown.Immediate)
            ending.await()
        }

    @Test
    fun theOwnerIsTheAskerOfTheClosesItMakes() {
        assertEquals("Owner(Drained)", CloseAsker.Owner(ScopeEnd.Drained).name)
        assertEquals("Owner(ParentEnded(BlockThrew))", CloseAsker.Owner(ScopeEnd.ParentEnded(ScopeEnd.BlockThrew)).name)
    }

    @Test
    fun aConnectionThatLeavesOnItsOwnIsNotEndedAgainAndItsSlotIsReused() =
        runTest(endWork) {
            val scope = ConnectionScope(CoroutineScope(Job()), config)
            val gone = fake("gone")
            val stays = fake("stays")
            val placed = scope.hold(gone)
            scope.hold(stays)
            scope.leave(placed)
            val ended = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown() }
            stays.gracefulStarted.await()
            stays.release.complete(Unit)
            ended.await()
            assertEquals(listOf("graceful:stays"), log.all)
        }

    @Test
    fun aCloseThatThrowsIsCloseFailedAndTheOthersStillClose() =
        runTest(endWork) {
            val bad =
                object : Owned {
                    override val at =
                        com.ditchoom.sansio.Where
                            .Link("bad")
                    override val onThrow = OnThrow.Cut

                    override suspend fun endGracefully(
                        by: ScopeEnd,
                        within: kotlin.time.Duration,
                    ): ShutdownReport = throw IllegalStateException("close failed")

                    override suspend fun endImmediately(
                        by: ScopeEnd,
                        why: UnfinishedWhy,
                    ): ShutdownReport = throw IllegalStateException("close failed")
                }
            val scope = ConnectionScope(CoroutineScope(Job()), config)
            val good = fake("good")
            assertNotNull(scope.admit(bad))
            scope.hold(good)
            val ended = async(start = CoroutineStart.UNDISPATCHED) { scope.shutdown() }
            good.gracefulStarted.await()
            good.release.complete(Unit)
            val report = assertIs<ShutdownReport.Incomplete>(ended.await())
            val why = assertIs<UnfinishedWhy.CloseFailed>(report.unfinished.single().why)
            assertEquals(
                "bad",
                report.unfinished
                    .single()
                    .at.name,
            )
            assertNotNull(why.failure)
            assertContentEquals(listOf("graceful:good"), log.all)
        }
}

/** [inner] counting what is dispatched through it. */
private class CountingDispatcher(
    private val inner: CoroutineDispatcher,
) : CoroutineDispatcher() {
    var dispatched = 0
        private set

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        dispatched++
        inner.dispatch(context, block)
    }
}
