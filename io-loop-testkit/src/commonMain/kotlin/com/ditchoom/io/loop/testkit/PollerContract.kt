package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.outcome.Value
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Something a poller can watch: readable from [fill] until [drain], and always writable. */
interface PollSource {
    val ref: SocketRef

    /** Any thread: makes the source readable. */
    fun fill()

    /** Takes everything [fill] made readable. */
    fun drain()

    fun close()
}

/** What a poller declares beyond the rules every poller keeps. */
sealed interface PollerCapability {
    /** Watched sources' write readiness is reported while write interest is on. */
    data object WriteReadiness : PollerCapability

    /** [source] makes a source the poller can watch whose send buffer can be full. */
    @Value
    class FullSources(
        val source: (Poller) -> FullSource,
    ) : PollerCapability
}

/** A [PollSource] whose room to send ends and comes back. */
interface FullSource : PollSource {
    /** Takes all the room there is. */
    fun stuff()

    /** Its peer reads: there is room again, at once or soon. */
    fun makeRoom()
}

/**
 * The contract of [Poller], the loop's one blocking call. A subclass gives a fresh poller and a source that poller can
 * watch; every rule runs against it. A rule its [capabilities] exclude is reported `NOT VERIFIED`, never passed.
 *
 * The rules: a wake from any thread ends the current or the next wait, so none is lost; a timed wait with nothing to report ends
 * as a deadline, and is not cut off at once (it may end a timer tick before its time, as Windows' selector does: the loop, not the
 * poller, keeps a deadline from running early, see `EarlyWakeTests`), and one already due does not block; a readable source is reported with its token, and again at every
 * wait until drained (level-triggered); a removed token is never reported, and its number may name another source; tokens
 * beyond the ready array's room show up in the next wait; write interest reports write readiness at every wait, also for a
 * source watched again, alone it reports nothing else, and none stops it; close is idempotent, and no wake after or during it reaches what it freed; a
 * steady wait allocates nothing where counted.
 */
abstract class PollerContract {
    /** A new poller; the suite closes it. */
    abstract fun poller(): Poller

    /** A source [poller] can watch; the suite closes it. */
    abstract fun source(poller: Poller): PollSource

    open val capabilities: Set<PollerCapability> = setOf(PollerCapability.WriteReadiness)

    /** Bytes a wait that reports one readable source and a wait ended by a wake may allocate together. */
    open val waitAllocationBudget: Long = 0L

    private val name: String get() = this::class.simpleName ?: "PollerContract"

    private class Rig(
        val poller: Poller,
    ) {
        val sources = ArrayList<PollSource>()
    }

    private fun rig(body: Rig.() -> Unit) {
        val rig = Rig(poller())
        try {
            rig.body()
        } finally {
            rig.sources.forEach { it.close() }
            rig.poller.close()
        }
    }

    private fun Rig.watched(token: Int): PollSource = source(poller).also { sources += it }.also { taken(poller.add(it.ref, token)) }

    /** The poller watches as asked: an open socket is never refused. */
    private fun taken(answer: PollerAnswer) = assertSame(PollerAnswer.Taken, answer, (answer as? PollerAnswer.Refused)?.failure?.toString())

    /** Waits up to [millis] once; the tokens it reported. */
    private fun Poller.tokensWithin(
        millis: Long,
        ready: ReadyTokens = ReadyTokens(CAPACITY),
    ): Set<Int> {
        val now = KitClock.now()
        await(NextDue.at((now + millis * NANOS_PER_MILLI).value), ready, now)
        return (0 until ready.count).map { ready.tokenAt(it) }.toSet()
    }

    /** Waits until [token] is reported or the bound passes; whether it was. */
    private fun Poller.reports(token: Int): Boolean {
        val until = KitClock.now() + BOUND_MILLIS * NANOS_PER_MILLI
        while (KitClock.now() < until) if (token in tokensWithin(WAIT_MILLIS)) return true
        return false
    }

    @Test
    @JupiterTest
    fun aWakeBeforeTheWaitEndsTheNextWaitAtOnce() =
        rig {
            poller.wake()
            val began = KitClock.now()
            val cause = poller.await(NextDue.None, ReadyTokens(CAPACITY), began)
            assertEquals(WakeCause.Woken, cause)
            assertTrue(KitClock.now() - began < BOUND_MILLIS * NANOS_PER_MILLI, "an owed wake ended the wait at once")
        }

    @Test
    @JupiterTest
    fun aWakeFromAnotherThreadEndsAWaitThatHasNoDeadline() =
        rig {
            val ended = AtomicInt(0)
            startThread("poller-contract-waker") {
                // A wake that lands before the wait begins is owed to it (the rule above), so this needs no ordering.
                pauseMillis(SETTLE_MILLIS)
                poller.wake()
                ended.store(1)
            }
            assertEquals(WakeCause.Woken, poller.await(NextDue.None, ReadyTokens(CAPACITY), KitClock.now()))
            waitUntil("the waker finished") { ended.load() == 1 }
        }

    @Test
    @JupiterTest
    fun aTimedWaitWithNothingToReportEndsAsADeadlineAndIsNotCutOffAtOnce() =
        rig {
            val began = KitClock.now()
            val now = KitClock.now()
            val cause = poller.await(NextDue.at((now + TIMED_MILLIS * NANOS_PER_MILLI).value), ReadyTokens(CAPACITY), now)
            val took = KitClock.now() - began
            assertEquals(WakeCause.Deadline, cause)
            // Not "at or after its deadline": a system's timer may end a wait a tick early (Windows did, after 19.4 ms of 20), and the loop
            // runs a deadline only when its own clock has reached it. A wait cut off at once ends in microseconds, whatever the tick.
            assertTrue(took >= NANOS_PER_MILLI, "a $TIMED_MILLIS ms wait was cut off after ${took / 1_000} us")
            assertTrue(took < BOUND_MILLIS * NANOS_PER_MILLI, "a $TIMED_MILLIS ms wait took ${took / NANOS_PER_MILLI} ms")
        }

    @Test
    @JupiterTest
    fun aWaitWhoseDeadlineHasPassedDoesNotBlock() =
        rig {
            val now = KitClock.now()
            val cause = poller.await(NextDue.at(now.value - 1), ReadyTokens(CAPACITY), now)
            assertEquals(WakeCause.Deadline, cause)
            assertTrue(KitClock.now() - now < BOUND_MILLIS * NANOS_PER_MILLI)
        }

    @Test
    @JupiterTest
    fun aReadableSourceIsReportedWithItsTokenAtEveryWaitUntilDrained() =
        rig {
            val source = watched(TOKEN)
            source.fill()
            assertTrue(poller.reports(TOKEN), "a filled source's token was reported")
            assertTrue(TOKEN in poller.tokensWithin(WAIT_MILLIS), "still readable, so reported again")
            source.drain()
            assertFalse(TOKEN in poller.tokensWithin(WAIT_MILLIS), "drained, so no longer reported")
        }

    @Test
    @JupiterTest
    fun aReadableSourceEndsAWaitWithNoDeadline() =
        rig {
            val source = watched(TOKEN)
            startThread("poller-contract-filler") {
                pauseMillis(SETTLE_MILLIS)
                source.fill()
            }
            val ready = ReadyTokens(CAPACITY)
            assertEquals(WakeCause.Readable, poller.await(NextDue.None, ready, KitClock.now()))
            assertEquals(TOKEN, ready.tokenAt(0))
        }

    @Test
    @JupiterTest
    fun aRemovedTokenIsNeverReportedAndItsNumberMayNameAnotherSource() =
        rig {
            val first = watched(TOKEN)
            poller.remove(TOKEN)
            first.fill()
            assertFalse(TOKEN in poller.tokensWithin(WAIT_MILLIS), "the removed source was reported under its old token")
            val second = watched(TOKEN)
            assertFalse(TOKEN in poller.tokensWithin(WAIT_MILLIS), "the token's new source is not readable, the old one is")
            second.fill()
            assertTrue(poller.reports(TOKEN), "the token's new source was reported")
        }

    /**
     * More sources stay ready than the loop's list has room for and than one wait of kqueue or epoll reports, and none is ever read: each is
     * named all the same. A poller that named the same ones at every wait would starve the others.
     */
    @Test
    @JupiterTest
    fun everySourceThatStaysReadyIsReportedHoweverManyAre() =
        rig {
            val tokens = (0 until MANY).map { TOKEN + it }
            tokens.forEach { watched(it).fill() }
            val seen = HashSet<Int>()
            val ready = ReadyTokens(1)
            val until = KitClock.now() + BOUND_MILLIS * NANOS_PER_MILLI
            var waits = 0
            while (seen.size < tokens.size && KitClock.now() < until) {
                seen += poller.tokensWithin(WAIT_MILLIS, ready)
                waits++
            }
            assertEquals(tokens.toSet(), seen, "after $waits waits")
        }

    @Test
    @JupiterTest
    fun writeInterestReportsWriteReadinessAndNoneStopsIt() =
        rig {
            if (PollerCapability.WriteReadiness !in capabilities) {
                return@rig notVerified(name, "writeInterestReportsWriteReadinessAndNoneStopsIt", "WriteReadiness")
            }
            watched(TOKEN)
            taken(poller.interest(TOKEN, WriteInterest.Wanted))
            val ready = ReadyTokens(CAPACITY)
            val now = KitClock.now()
            assertEquals(WakeCause.Writable, poller.await(NextDue.at((now + BOUND_MILLIS * NANOS_PER_MILLI).value), ready, now))
            assertEquals(TOKEN, ready.tokenAt(0))
            taken(poller.interest(TOKEN, WriteInterest.None))
            assertFalse(TOKEN in poller.tokensWithin(WAIT_MILLIS), "write interest off, yet the idle source was reported")
        }

    /** A socket left alone for a while and watched again: what waits for room there has no other wake, so room is a level and not an edge. */
    @Test
    @JupiterTest
    fun aSourceWatchedAgainWithWriteInterestReportsItsRoomAtEveryWait() =
        rig {
            if (PollerCapability.WriteReadiness !in capabilities) {
                return@rig notVerified(name, "aSourceWatchedAgainWithWriteInterestReportsItsRoomAtEveryWait", "WriteReadiness")
            }
            val source = watched(TOKEN)
            taken(poller.interest(TOKEN, WriteInterest.Wanted))
            assertTrue(poller.reports(TOKEN), "it has room")
            poller.remove(TOKEN)
            assertFalse(TOKEN in poller.tokensWithin(WAIT_MILLIS), "off the poller, yet reported")
            taken(poller.add(source.ref, TOKEN))
            taken(poller.interest(TOKEN, WriteInterest.Wanted))
            repeat(2) { wait ->
                val ready = ReadyTokens(CAPACITY)
                val now = KitClock.now()
                val cause = poller.await(NextDue.at((now + BOUND_MILLIS * NANOS_PER_MILLI).value), ready, now)
                assertEquals(WakeCause.Writable, cause, "wait ${wait + 1} after it was watched again")
                assertEquals(TOKEN, ready.tokenAt(0))
            }
        }

    /** Its owner reads nothing until there is room: what waits there must not end every wait, and is reported once the owner reads again. */
    @Test
    @JupiterTest
    fun aSourceWatchedForRoomAloneIsNotReportedForWhatItHoldsUntilItIsReadAgain() =
        rig {
            if (PollerCapability.WriteReadiness !in capabilities) {
                return@rig notVerified(name, "aSourceWatchedForRoomAloneIsNotReportedForWhatItHoldsUntilItIsReadAgain", "WriteReadiness")
            }
            val source = watched(TOKEN)

            fun cause(): WakeCause {
                val now = KitClock.now()
                return poller.await(NextDue.at((now + BOUND_MILLIS * NANOS_PER_MILLI).value), ReadyTokens(CAPACITY), now)
            }
            source.fill()
            assertTrue(poller.reports(TOKEN), "it holds something")
            for (back in listOf(WriteInterest.None, WriteInterest.Wanted)) {
                taken(poller.interest(TOKEN, WriteInterest.Alone))
                repeat(2) { assertEquals(WakeCause.Writable, cause(), "reported for what it holds") }
                taken(poller.interest(TOKEN, back))
                assertEquals(WakeCause.Readable, cause(), "what it held all along, once it is read again ($back)")
            }
            taken(poller.interest(TOKEN, WriteInterest.Alone))
            poller.remove(TOKEN)
            taken(poller.add(source.ref, TOKEN))
            assertEquals(WakeCause.Readable, cause(), "added again, it is read")
        }

    @Test
    @JupiterTest
    fun unreadWhileFull() = edge(PollerEdge.UnreadWhileFull)

    /** Exhaustive, so an edge without a row does not compile. */
    private fun edge(edge: PollerEdge<*>) =
        when (edge) {
            PollerEdge.UnreadWhileFull ->
                when (PollerEdge.UnreadWhileFull.on(hostSystem()).does) {
                    PollerEdge.UnreadWhileFull.Does.EndsEveryWait -> unreadEndsEveryWaitWhileFull()
                }
        }

    private fun unreadEndsEveryWaitWhileFull() =
        rig {
            val full =
                capabilities.firstNotNullOfOrNull { it as? PollerCapability.FullSources }
                    ?: return@rig notVerified(name, "unreadWhileFull", "FullSources")
            val source = full.source(poller).also { sources += it }
            taken(poller.add(source.ref, TOKEN))

            fun cause(millis: Long): WakeCause {
                val now = KitClock.now()
                return poller.await(NextDue.at((now + millis * NANOS_PER_MILLI).value), ReadyTokens(CAPACITY), now)
            }
            source.stuff()
            source.fill()
            assertEquals(WakeCause.Readable, cause(BOUND_MILLIS), "it holds something")
            taken(poller.interest(TOKEN, WriteInterest.Wanted))
            repeat(3) { assertEquals(WakeCause.Readable, cause(BOUND_MILLIS), "what it holds ends every wait, though it is full") }
            taken(poller.interest(TOKEN, WriteInterest.Alone))
            assertEquals(WakeCause.Deadline, cause(WAIT_MILLIS), "nothing to do until there is room")
            val until = KitClock.now() + BOUND_MILLIS * NANOS_PER_MILLI
            var woke = WakeCause.Deadline
            while (woke == WakeCause.Deadline && KitClock.now() < until) {
                source.makeRoom()
                woke = cause(SHORT_MILLIS)
            }
            assertEquals(WakeCause.Writable, woke, "there is room")
            taken(poller.interest(TOKEN, WriteInterest.None))
            assertEquals(WakeCause.Readable, cause(BOUND_MILLIS), "read again")
        }

    @Test
    @JupiterTest
    fun aSecondCloseAndAWakeAfterTheCloseReachNothing() {
        val poller = poller()
        poller.close()
        poller.close()
        poller.wake()
    }

    @Test
    @JupiterTest
    fun wakesRacingTheCloseNeverReachWhatItFreed() {
        repeat(CLOSE_RACES) {
            val poller = poller()
            val started = AtomicInt(0)
            val done = AtomicInt(0)
            repeat(WAKERS) {
                startThread("poller-contract-close-race") {
                    started.incrementAndFetch()
                    repeat(WAKES) { poller.wake() }
                    done.incrementAndFetch()
                }
            }
            waitUntil("the wakers started") { started.load() == WAKERS }
            poller.close()
            waitUntil("the wakers finished") { done.load() == WAKERS }
        }
    }

    @Test
    @JupiterTest
    fun aSteadyWaitAllocatesNothing() =
        rig {
            val counted = allocatedBytes(currentThreadKey())
            if (counted !is Allocated.Counted) return@rig notVerified(name, "aSteadyWaitAllocatesNothing", "a counting runtime")
            watched(TOKEN).fill()
            val ready = ReadyTokens(CAPACITY)

            fun round() {
                repeat(WAITS) {
                    val now = KitClock.now()
                    poller.await(NextDue.at((now + BOUND_MILLIS * NANOS_PER_MILLI).value), ready, now)
                    poller.wake()
                }
            }
            repeat(WARM_UP) { round() }
            val bytes =
                LongArray(ROUNDS) {
                    val before = counted.bytes.read()
                    round()
                    counted.bytes.read() - before
                }
            // The least of the rounds: a JIT compile request charges the thread that asked for it once.
            assertTrue(bytes.min() <= waitAllocationBudget, "bytes per $WAITS waits, by round: ${bytes.toList()}")
        }

    private companion object {
        const val TOKEN = 5
        const val CAPACITY = 16

        /** More than the 256 one wait of our own pollers, or of the JDK's on macOS and Windows, reports. */
        const val MANY = 300
        const val WAIT_MILLIS = 50L
        const val SHORT_MILLIS = 10L
        const val TIMED_MILLIS = 20L
        const val SETTLE_MILLIS = 30L
        const val CLOSE_RACES = 20
        const val WAKERS = 4
        const val WAKES = 200
        const val WARM_UP = 20
        const val ROUNDS = 8
        const val WAITS = 256
    }
}
