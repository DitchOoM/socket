package com.ditchoom.sansio.call

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.EvidenceBudget
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.Unavailable
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class RetryTest {
    private val clock = VirtualClock()
    private val noJitter = RetryPolicy.Default.withJitter(0.0).withBackoff(100.milliseconds, 1.seconds)

    private fun call(
        replay: ReplaySafety,
        vararg failures: Failure,
    ): EchoCall = EchoCall(CallId(7), replay).also { c -> c.answers = ArrayDeque(failures.map { CallResult.failed(it) }) }

    private fun busy(): Failure = EchoUnavailable.Busy

    private fun describe(r: CallResult<String>): String = r.fold({ "ok $it" }, { "failed $it" })

    @Test
    fun aSafeCallIsRetriedAfterADoublingWaitOnTheGivenClock() {
        val c = call(ReplaySafety.Safe, busy(), busy())
        val bound = Interceptors.of(retry(noJitter, clock)).wrap(c, c)
        val run = Started { bound.run() }
        assertEquals(1, c.runs)
        clock.advance(100.milliseconds.inWholeNanoseconds - 1)
        assertEquals(1, c.runs, "not before the first wait")
        clock.advance(1)
        assertEquals(2, c.runs)
        clock.advance(199.milliseconds.inWholeNanoseconds)
        assertNull(run.result, "the second wait is twice the first")
        clock.advance(1.milliseconds.inWholeNanoseconds)
        assertEquals("ok echo", describe(run.value))
        assertEquals(3, c.runs)
    }

    @Test
    fun anUnsafeCallIsRetriedOnlyWhenThePeerDidNotProcessIt() {
        val unsafe = call(ReplaySafety.Unsafe, busy())
        assertEquals(
            "failed ${EchoUnavailable.Busy}",
            describe(Started { Interceptors.of(retry(noJitter, clock)).wrap(unsafe, unsafe).run() }.value),
        )
        assertEquals(1, unsafe.runs)

        val notProcessed = call(ReplaySafety.Unsafe, EchoUnavailable.NotProcessed)
        val run = Started { Interceptors.of(retry(noJitter, clock)).wrap(notProcessed, notProcessed).run() }
        clock.advance(100.milliseconds.inWholeNanoseconds)
        assertEquals("ok echo", describe(run.value))
        assertEquals(2, notProcessed.runs)
    }

    @Test
    fun goneAndNeverThisAreNeverRetried() {
        val gone = call(ReplaySafety.Safe, End.WeFinished)
        assertEquals("failed ${End.WeFinished}", describe(Started { Interceptors.of(retry(noJitter, clock)).wrap(gone, gone).run() }.value))
        val never = call(ReplaySafety.Safe, EchoRejected.TooLarge)
        assertEquals(
            "failed ${EchoRejected.TooLarge}",
            describe(Started { Interceptors.of(retry(noJitter, clock)).wrap(never, never).run() }.value),
        )
        assertEquals(1, gone.runs + never.runs - 1)
    }

    /** The whole rule: what the protocol says of the failure, and whether the call is safe to repeat. */
    @Test
    fun aFailureIsRepeatedAsTheProtocolSaysAndTheCallAllows() {
        fun retried(
            failure: Failure,
            replay: ReplaySafety,
        ): Boolean {
            val c = call(replay, failure)
            val run = Started { Interceptors.of(retry(noJitter, clock)).wrap(c, c).run() }
            clock.advance(1.seconds.inWholeNanoseconds)
            check(run.result != null)
            return c.runs > 1
        }
        val rows =
            listOf(
                Triple(EchoUnavailable.NotProcessed, true, true),
                Triple(EchoUnavailable.Busy, true, false),
                Triple(RetryBudgetSpent, true, false),
                Triple(EchoRejected.TooLarge, false, false),
                Triple(End.WeFinished, false, false),
            )
        for ((failure, safe, unsafe) in rows) {
            assertEquals(safe, retried(failure, ReplaySafety.Safe), "$failure, safe")
            assertEquals(unsafe, retried(failure, ReplaySafety.Unsafe), "$failure, unsafe")
        }
    }

    @Test
    fun aFailureTheRetrySupersedesGivesItsEvidenceBackAndTheAnsweredOneIsTheCallersToRead() {
        val kept = EvidenceBudget()

        class Wrong : End.Violated {
            override val code: WireCode get() = RawCode(1)
            override val spec: SpecRef get() = SpecRef("echo 1")
            override val at: FrameKind get() = FrameKind.None
            override val path: String get() = "Echo/Wrong"
            override val evidence: Evidence = kept.capture(8, 8) { 'x'.code.toByte() }
        }

        val violating =
            object : CallInfo by EchoCall(CallId(1), ReplaySafety.Safe), Attempt<String> {
                override suspend fun run(): CallResult<String> = CallResult.failed(Wrong())

                override fun repeat(why: Failure): Repeat = Repeat.Always
            }
        val run = Started { Interceptors.of(retry(noJitter.withAttempts(3), clock)).wrap(violating, violating).run() }
        repeat(2) { clock.advance(10.seconds.inWholeNanoseconds) }
        assertEquals(8L, kept.limits.totalBytes - kept.remaining(), "three failures made, one answered")
        val read = run.value.outcome().fold({ "" }, { (it as Wrong).evidence.decodeToString() })
        assertEquals("xxxxxxxx", read)
        assertEquals(kept.limits.totalBytes, kept.remaining(), "handled by the caller: given back")
    }

    @Test
    fun pastTheAttemptsTheLastFailureIsTheAnswer() {
        val c = call(ReplaySafety.Safe, busy(), busy(), busy())
        val run = Started { Interceptors.of(retry(noJitter.withAttempts(2), clock)).wrap(c, c).run() }
        clock.advance(1.seconds.inWholeNanoseconds)
        assertEquals("failed ${EchoUnavailable.Busy}", describe(run.value))
        assertEquals(2, c.runs)
    }

    @Test
    fun pastTheBudgetTheCallFailsRetryBudgetSpent() {
        val tight = noJitter.withBudget(RetryBudget.Default.withPercent(0).withMinimum(1))
        val interceptor = retry(tight, clock)
        val first = call(ReplaySafety.Safe, busy())
        val run = Started { Interceptors.of(interceptor).wrap(first, first).run() }
        clock.advance(100.milliseconds.inWholeNanoseconds)
        assertEquals("ok echo", describe(run.value), "the minimum allows one retry")
        val second = call(ReplaySafety.Safe, busy())
        val refused = Started { Interceptors.of(interceptor).wrap(second, second).run() }.value
        assertEquals("failed $RetryBudgetSpent", describe(refused))
        assertTrue(refused.fold({ false }, { it is Unavailable }))
        assertEquals(1, second.runs)
    }

    @Test
    fun theBudgetIsAShareOfTheCallsInTheWindowAndTheWindowSlides() {
        val budget =
            BudgetCounter(
                RetryBudget.Default
                    .withPercent(20)
                    .withMinimum(0)
                    .withWindow(10.seconds),
            )
        val second = 1.seconds.inWholeNanoseconds
        repeat(10) { budget.deposit(0) }
        assertEquals(true, budget.withdraw(0))
        assertEquals(true, budget.withdraw(5 * second))
        assertEquals(false, budget.withdraw(5 * second), "20 % of 10 calls is 2")
        assertEquals(false, budget.withdraw(3 * second), "a reading behind the window counts in the current bucket")
        assertEquals(false, budget.withdraw(10 * second), "the calls of second 0 left; the retry of second 0 left too")
        repeat(5) { budget.deposit(10 * second) }
        assertEquals(false, budget.withdraw(10 * second), "5 calls allow 1; the one of second 5 is still in")
        assertEquals(true, budget.withdraw(15 * second), "second 5 left the window")
    }

    @Test
    fun jitterShortensEachWaitDeterministicallyWithinItsShare() {
        fun firstWait(id: Long): Long {
            val clock = VirtualClock()
            val c = EchoCall(CallId(id), ReplaySafety.Safe).also { it.answers = ArrayDeque(listOf(CallResult.failed(busy()))) }
            val run = Started { Interceptors.of(retry(RetryPolicy.Default.withBackoff(1.seconds, 1.seconds), clock)).wrap(c, c).run() }
            var waited = 0L
            while (run.result == null) {
                clock.advance(1.milliseconds.inWholeNanoseconds)
                waited += 1
            }
            return waited
        }
        val waits = (1L..8L).map { firstWait(it) }
        assertEquals(waits, (1L..8L).map { firstWait(it) }, "the same call at the same time waits the same")
        assertTrue(waits.all { it in 500..1000 }, "within half of 1 s: $waits")
        assertTrue(waits.toSet().size > 1, "spread: $waits")
    }

    @Test
    fun aPolicyOrBudgetOutsideItsRangeIsRefusedTyped() {
        assertEquals(RetrySetting.Attempts, assertFailsWith<RetryPolicyOutOfRange> { RetryPolicy.Default.withAttempts(0) }.setting)
        assertEquals(
            RetrySetting.Backoff,
            assertFailsWith<RetryPolicyOutOfRange> { RetryPolicy.Default.withBackoff(2.seconds, 1.seconds) }.setting,
        )
        assertEquals(RetrySetting.Jitter, assertFailsWith<RetryPolicyOutOfRange> { RetryPolicy.Default.withJitter(1.5) }.setting)
        assertEquals(RetrySetting.BudgetPercent, assertFailsWith<RetryPolicyOutOfRange> { RetryBudget.Default.withPercent(-1) }.setting)
        assertEquals(
            RetrySetting.BudgetWindow,
            assertFailsWith<RetryPolicyOutOfRange> { RetryBudget.Default.withWindow(1.milliseconds) }.setting,
        )
        assertEquals(RetrySetting.BudgetMinimum, assertFailsWith<RetryPolicyOutOfRange> { RetryBudget.Default.withMinimum(-1) }.setting)
    }
}
