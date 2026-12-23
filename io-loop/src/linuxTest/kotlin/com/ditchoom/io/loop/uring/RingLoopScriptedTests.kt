@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import com.ditchoom.io.loop.uring.linux.io_uring_prep_recv
import com.ditchoom.io.loop.uring.linux.io_uring_sqe_set_data64
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import platform.posix.EAGAIN
import platform.posix.EBADFD
import platform.posix.ECANCELED
import platform.posix.EINVAL
import platform.posix.ENOMEM
import platform.posix.EPERM
import platform.posix.MSG_DONTWAIT
import platform.posix.POLLIN
import platform.posix.pipe
import platform.posix.recv
import platform.posix.write
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * The ring's loop on a script for the kernel ([ScriptedKernel]): how it ends, what it does with a refusal, and the order of what it
 * does in one turn. None of it waits for a clock: a refusal is counted, and a deadline is passed by moving a held clock.
 */
class RingLoopScriptedTests {
    /** Poll on [readEnd]: parked until the pipe is written to. */
    private fun park(
        readEnd: Int,
        sqe: kotlinx.cinterop.CPointer<com.ditchoom.io.loop.uring.linux.io_uring_sqe>,
    ) = io_uring_prep_poll_add(sqe, readEnd, POLLIN.toUInt())

    // ── a refused ring: the sleeps are counted, so the 2 s are no matter of speed ──

    @Test
    fun aRefusedWaitIsSleptOutByTheExactSleepsAndThenTheRingIsGivenUp() =
        onAFreshRing {
            val kernel =
                ScriptedKernel().apply {
                    failWaits(-EPERM)
                    liftAfterRefusals.value = SLEEPS_BEFORE_GIVING_UP.size + 5
                }
            withKernel(kernel) { engine ->
                val before = engine.loopTurns
                val refused =
                    withEnds({ pipe(it) }) { readEnd, _ ->
                        assertFailsWith<IoUringFailure> { engine.submitAndWait { sqe, _ -> park(readEnd, sqe) } }
                    }
                assertEquals(EPERM, refused.errno)
                assertEquals(SLEEPS_BEFORE_GIVING_UP, kernel.pauses)
                assertEquals(
                    SLEEPS_BEFORE_GIVING_UP.size + 1,
                    kernel.waitCalls.value,
                    "a wait for every sleep, and the one that was given up",
                )
                assertEquals(SLEEPS_BEFORE_GIVING_UP.size + 1L, engine.loopTurns - before)
            }
        }

    // ── a refused submit is judged as a refused wait ──

    @Test
    fun aRefusedSubmitEndsTheRingAfterTheSameSleepsAsARefusedWait() =
        onAFreshRing {
            val kernel =
                ScriptedKernel().apply {
                    failSubmits(-EBADFD, ScriptedKernel.FOREVER)
                    liftAfterRefusals.value = SLEEPS_BEFORE_GIVING_UP.size + 5
                }
            withKernel(kernel) { engine ->
                val refused = assertFailsWith<IoUringFailure> { nop(engine) }
                assertEquals(EBADFD, refused.errno)
                assertTrue("io_uring_enter" in refused.message.orEmpty(), "${refused.message}")
                assertEquals(SLEEPS_BEFORE_GIVING_UP, kernel.pauses)
            }
            assertEquals(0, nop(), "the next ring works")
        }

    /**
     * A turn whose queue is full asks the kernel more than once, and counts as one refusal: the ring has as long as with one operation.
     * The loop is held in its first wait until every operation is queued: its pauses take no time here, so it could give the ring up
     * while the test still submits, and what comes after that starts a ring of its own, with sleeps of its own.
     */
    @Test
    fun aRefusedSubmitOfAFullQueueEndsTheRingNoSooner() =
        onAFreshRing {
            val kernel =
                ScriptedKernel().apply {
                    failSubmits(-EBADFD, ScriptedKernel.FOREVER)
                    liftAfterRefusals.value = 5 * SLEEPS_BEFORE_GIVING_UP.size
                }
            withKernel(kernel) { engine ->
                val allQueued = CompletableDeferred<Unit>()
                kernel.onWait.value = { runBlocking { allQueued.await() } }
                val refused =
                    try {
                        List(engine.queueDepth + 100) {
                            async(start = CoroutineStart.UNDISPATCHED) { assertFailsWith<IoUringFailure> { nop(engine) }.errno }
                        }
                    } finally {
                        allQueued.complete(Unit)
                    }
                assertEquals(setOf(EBADFD), withTimeout(WAIT) { refused.awaitAll() }.toSet())
                assertEquals(1, engine.ringsCreated.value, "one ring had every operation")
                assertEquals(SLEEPS_BEFORE_GIVING_UP, kernel.pauses)
            }
        }

    /** A shortage may leave memory with the kernel, so it ends nothing, however long it lasts; the state shows in the failure report. */
    @Test
    fun aShortageOfTheSubmitIsWaitedOutLongerThanARefusalIsAndShowsInTheReport() =
        onAFreshRing {
            val kernel = ScriptedKernel().apply { failSubmits(-EAGAIN, 200) }
            val seen = AtomicInt(0)
            withKernel(kernel) { engine ->
                kernel.onWait.value = { if (engine.lastSubmitResult == -EAGAIN) seen.incrementAndGet() }
                assertEquals(0, nop(engine))
                assertEquals(
                    200,
                    kernel.pauses.size,
                    "a pause for every refusal, well past the ${SLEEPS_BEFORE_GIVING_UP.size} that end a refusal",
                )
                assertTrue(kernel.pauses.all { it <= 64_000 })
                assertTrue(seen.value > 0, "the failure report never showed the shortage")
            }
        }

    // ── a stopped loop and a loop ended by an Error do not tell before the kernel has answered the cancels ──

    @Test
    fun aStoppedLoopReadsTheAnswerOfItsCancelsBeforeItTellsAnyCaller() =
        onAFreshRing {
            val kernel = ScriptedKernel()
            withKernel(kernel) { engine ->
                withSockets { near, _ ->
                    memScoped {
                        val buffer = alloc<LongVar>()
                        val toldAfter = CompletableDeferred<Int>()
                        CoroutineScope(Dispatchers.Unconfined).launch {
                            engine.submitAndWait { sqe, _ -> io_uring_prep_recv(sqe, near, buffer.ptr, 8uL, 0) }
                            toldAfter.complete(kernel.waitCalls.value)
                        }
                        assertEquals(0, nop(engine))
                        val stoppedAfter = AtomicInt(-1)
                        // Stopped from the loop's own thread: it does not wait for itself, and no wait of the loop follows but its end's.
                        onTheLoopsThread(engine) {
                            stoppedAfter.value = kernel.waitCalls.value
                            engine.cleanup()
                        }
                        val told = withTimeout(WAIT) { toldAfter.await() }
                        assertTrue(
                            told > stoppedAfter.value,
                            "the caller was told after $told waits, the loop was stopped after ${stoppedAfter.value}",
                        )
                    }
                }
            }
        }

    @Test
    fun aLoopEndedByAnErrorReadsTheAnswerOfItsCancelsBeforeItTellsAnyCaller() =
        onAFreshRing {
            val kernel = ScriptedKernel()
            withKernel(kernel) { engine ->
                withEnds({ pipe(it) }) { readEnd, _ ->
                    val toldAfter = CompletableDeferred<Int>()
                    CoroutineScope(Dispatchers.Unconfined).launch {
                        try {
                            engine.submitAndWait { sqe, _ -> park(readEnd, sqe) }
                        } catch (_: IoUringFailure) {
                            toldAfter.complete(kernel.waitCalls.value)
                        }
                    }
                    val thrownAfter = AtomicInt(-1)
                    assertFailsWith<NotImplementedError> {
                        receiveWithHook(engine) {
                            thrownAfter.value = kernel.waitCalls.value
                            TODO("a decoder")
                        }
                    }
                    val told = withTimeout(WAIT) { toldAfter.await() }
                    assertTrue(told > thrownAfter.value, "the caller was told after $told waits, the Error came after ${thrownAfter.value}")
                }
            }
        }

    // ── a ring that is given up: the kernel is asked for each operation, and a caller is told only when it has let go ──

    /** What the kernel parked before every call was refused is cancelled by another call: the caller is told, and nothing lands in its buffer after. */
    @Test
    fun aRingGivenUpTellsAReceiverOnlyWhenTheKernelHasLetGoOfItsBuffer() =
        onAFreshRing {
            val kernel = ScriptedKernel()
            withKernel(kernel) { engine ->
                withSockets { near, far ->
                    memScoped {
                        val buffer = alloc<LongVar>().apply { value = 0L }
                        val sent = alloc<LongVar>().apply { value = 42L }
                        val told = CompletableDeferred<Pair<Int, Long>>()
                        CoroutineScope(Dispatchers.Unconfined).launch {
                            val refused =
                                assertFailsWith<IoUringFailure> {
                                    engine.submitAndWait { sqe, _ -> io_uring_prep_recv(sqe, near, buffer.ptr, 8uL, 0) }
                                }
                            check(write(far, sent.ptr, 8uL) == 8L)
                            told.complete(refused.errno to recv(near, alloc<LongVar>().ptr, 8uL, MSG_DONTWAIT))
                        }
                        assertEquals(0, nop(engine))
                        kernel.failWaits(-EPERM)
                        val (errno, stillThere) = withTimeout(WAIT) { told.await() }
                        assertEquals(EPERM, errno)
                        assertEquals(0L, buffer.value, "the kernel wrote into the buffer of a caller that was told its receive is over")
                        assertEquals(8L, stillThere, "the bytes are still the socket's")
                        assertTrue(kernel.cancelNowCalls.value > 0)
                        assertEquals(0, engine.keptForTheKernel.size)
                    }
                }
            }
        }

    /** A kernel that would not say either: the caller is not told, so its buffer is not given back, and the report counts it. */
    @Test
    fun anOperationTheKernelIsNotDoneWithIsKeptAndCounted() =
        onAFreshRing {
            val kernel = ScriptedKernel()
            withKernel(kernel) { engine ->
                withEnds({ pipe(it) }) { readEnd, _ ->
                    val parked =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            engine.submitAndWait { sqe, _ -> park(readEnd, sqe) }
                        }
                    assertEquals(0, nop(engine))
                    val life = assertIs<PollerState.Running>(engine.pollerState)
                    kernel.cancelNowAnswer.value = -EINVAL
                    kernel.failWaits(-EPERM)
                    withTimeout(WAIT) { life.ended.await() }
                    assertEquals(1, engine.keptForTheKernel.size)
                    assertFalse(parked.isCompleted, "a caller was told that its operation is over while the kernel held it")
                    assertTrue("keptForTheKernel=1" in engine.diagnosticSnapshot())
                    kernel.lift()
                    assertEquals(0, nop(engine), "the next ring works")
                    // The pipe's poll is over with its ring by now; only this test's coroutine is left to end.
                    engine.keptForTheKernel.forEach { it.deferred.complete(RingCompletion.Kernel(-ECANCELED)) }
                    assertEquals(-ECANCELED, parked.await())
                }
            }
        }

    /** Entries the kernel never read hold nothing of their callers: they are told whatever the kernel says. */
    @Test
    fun anOperationTheKernelNeverTookIsToldThoughTheKernelSaysNothing() =
        onAFreshRing {
            val kernel =
                ScriptedKernel().apply {
                    cancelNowAnswer.value = -EINVAL
                    failSubmits(-EPERM, ScriptedKernel.FOREVER)
                    liftAfterRefusals.value = SLEEPS_BEFORE_GIVING_UP.size + 5
                }
            withKernel(kernel) { engine ->
                val told = CompletableDeferred<Int>()
                CoroutineScope(Dispatchers.Unconfined).launch { told.complete(assertFailsWith<IoUringFailure> { nop(engine) }.errno) }
                assertEquals(EPERM, withTimeout(WAIT) { told.await() })
                assertEquals(0, engine.keptForTheKernel.size)
            }
        }

    // ── a cancel that came while its operation was running is asked again, whoever asked ──

    @Test
    fun aCancelOfACallerThatCameTooEarlyIsAskedAgain() =
        aCancelThatCameTooEarly { engine, readEnd, _ ->
            val target = AtomicLong(0L)
            val parked =
                async(start = CoroutineStart.UNDISPATCHED) {
                    engine.submitAndWait { sqe, userData ->
                        target.value = userData
                        park(readEnd, sqe)
                    }
                }
            assertEquals(0, nop(engine))
            // As a close does: what is parked names itself on the loop's thread.
            engine.cancelOperation { target.value }
            assertEquals(-ECANCELED, withTimeout(WAIT) { parked.await() })
        }

    @Test
    fun aCancelOfADeadlineThatCameTooEarlyIsAskedAgain() =
        aCancelThatCameTooEarly { engine, readEnd, clock ->
            val parked =
                async(
                    start = CoroutineStart.UNDISPATCHED,
                ) { engine.submitAndWait(expiryAfter(1.seconds, clock)) { sqe, _ -> park(readEnd, sqe) } }
            assertEquals(0, nop(engine))
            clock += 2.seconds
            assertEquals(0, nop(engine))
            assertEquals(RingCompletion.DeadlineExpired, withTimeout(WAIT) { parked.await() })
        }

    @Test
    fun aCancelOfTheLoopsEndThatCameTooEarlyIsAskedAgain() =
        aCancelThatCameTooEarly { engine, readEnd, _ ->
            val parked = async(start = CoroutineStart.UNDISPATCHED) { engine.submitAndWait { sqe, _ -> park(readEnd, sqe) } }
            assertEquals(0, nop(engine))
            val life = assertIs<PollerState.Running>(engine.pollerState)
            // From the loop's own thread, so that a loop that never ends holds up no thread of this test.
            onTheLoopsThread(engine) { engine.cleanup() }
            withTimeout(WAIT) { life.ended.await() }
            assertEquals(-ECANCELED, withTimeout(WAIT) { parked.await() })
        }

    private fun aCancelThatCameTooEarly(ends: suspend CoroutineScope.(IoUringEngine, Int, TestTimeSource) -> Unit) =
        onAFreshRing {
            val kernel = ScriptedKernel().apply { cancelsThatComeTooEarly.value = 2 }
            withKernel(kernel) { engine ->
                withEnds({ pipe(it) }) { readEnd, _ ->
                    ends(engine, readEnd, TestTimeSource())
                    assertEquals(0, kernel.cancelsThatComeTooEarly.value, "not every scripted answer was used: ${kernel.events}")
                }
            }
        }

    // ── a caller's limit counts while the kernel is short of memory ──

    /** The kernel takes no entry, for longer than the test looks. The clock is held; a caller's limit ends its operation all the same. */
    @Test
    fun aDeadlinePassesWhileTheKernelTakesNoEntries() =
        onAFreshRing {
            val kernel = ScriptedKernel()
            val clock = TestTimeSource()
            withKernel(kernel) { engine ->
                withEnds({ pipe(it) }) { readEnd, _ ->
                    fun bounded() =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            engine.submitAndWait(expiryAfter(1.seconds, clock)) { sqe, _ -> park(readEnd, sqe) }
                        }
                    val held = bounded()
                    assertEquals(0, nop(engine))
                    kernel.failSubmits(-ENOMEM, ScriptedKernel.FOREVER)
                    val prepared = bounded()
                    val filling =
                        List(engine.queueDepth + 100) {
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                engine.submitAndWait {
                                    sqe,
                                    _,
                                    ->
                                    park(readEnd, sqe)
                                }
                            }
                        }
                    val waiting = bounded()
                    val given = async(start = CoroutineStart.UNDISPATCHED) { engine.submitAndWait { sqe, _ -> park(readEnd, sqe) } }
                    kernel.awaitAWaitWhen { engine.submissionQueueIsEmpty }
                    assertFalse(held.isCompleted || prepared.isCompleted || waiting.isCompleted)
                    clock += 2.seconds
                    for ((which, one) in listOf("held by the kernel" to held, "prepared" to prepared, "waiting for a place" to waiting)) {
                        assertEquals(RingCompletion.DeadlineExpired, withTimeoutOrNull(WAIT) { one.await() }, which)
                    }
                    // A caller that gives up has its limit in its own hands.
                    given.cancel()
                    withTimeout(WAIT) { given.join() }
                    filling.forEach { it.cancel() }
                    withTimeout(WAIT) { filling.forEach { it.join() } }
                    assertTrue(kernel.submitFailures.value > 0, "the kernel took entries again")
                }
            }
        }

    /** The kernel had not read its entry when the receiver was told: once the kernel takes entries again, nothing lands in that buffer. */
    @Test
    fun aReceiveThatEndedBeforeTheKernelTookItIsNeverStarted() =
        onAFreshRing {
            val kernel = ScriptedKernel()
            val clock = TestTimeSource()
            withKernel(kernel) { engine ->
                withSockets { near, far ->
                    memScoped {
                        val buffer = alloc<LongVar>().apply { value = 0L }
                        val sent = alloc<LongVar>().apply { value = 42L }
                        assertEquals(0, nop(engine))
                        kernel.failSubmits(-ENOMEM, ScriptedKernel.FOREVER)
                        val receive =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                engine.submitAndWait(
                                    expiryAfter(1.seconds, clock),
                                ) { sqe, _ -> io_uring_prep_recv(sqe, near, buffer.ptr, 8uL, 0) }
                            }
                        kernel.awaitAWaitWhen { engine.submissionQueueIsEmpty }
                        clock += 2.seconds
                        assertEquals(RingCompletion.DeadlineExpired, withTimeoutOrNull(WAIT) { receive.await() })
                        assertTrue(kernel.submitFailures.value > 0, "the kernel took entries again")
                        check(write(far, sent.ptr, 8uL) == 8L)
                        kernel.lift()
                        assertEquals(0, nop(engine))
                        assertEquals(0L, buffer.value, "the kernel wrote into the buffer of a receive that had ended")
                        assertEquals(8L, recv(near, alloc<LongVar>().ptr, 8uL, MSG_DONTWAIT), "the bytes are still the socket's")
                    }
                }
            }
        }

    // ── a deadline and a completion in the same turn ──

    /** The data came in the very turn the deadline passed: the receive has its data, and no cancel is sent for it. */
    @Test
    fun aCompletionIsReadBeforeADeadlineThatPassedInTheSameTurnIsJudged() =
        onAFreshRing {
            val kernel = ScriptedKernel()
            val clock = TestTimeSource()
            val armed = AtomicInt(0)
            kernel.afterWait.value = { result ->
                if (armed.value == 1 && result >= 0) clock += 2.seconds
            }
            withKernel(kernel) { engine ->
                withSockets { near, far ->
                    memScoped {
                        val buffer = alloc<LongVar>()
                        val sent = alloc<LongVar>().apply { value = 42L }
                        val received =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                engine.submitAndWait(
                                    expiryAfter(1.seconds, clock),
                                ) { sqe, _ -> io_uring_prep_recv(sqe, near, buffer.ptr, 8uL, 0) }
                            }
                        assertEquals(0, nop(engine))
                        val cancelsBefore = engine.timeoutCancelSubmitCount.value
                        armed.value = 1
                        check(write(far, sent.ptr, 8uL) == 8L)
                        assertEquals(8, assertIs<RingCompletion.Kernel>(withTimeout(WAIT) { received.await() }).result)
                        assertEquals(
                            cancelsBefore,
                            engine.timeoutCancelSubmitCount.value,
                            "a cancel was sent for an operation that had ended",
                        )
                    }
                }
            }
        }

    /** A close cancelled the receive and its deadline passed in the same turn: it was the close that ended it. */
    @Test
    fun aReceiveEndedByACloseDoesNotReadAsItsDeadline() =
        onAFreshRing {
            val kernel = ScriptedKernel()
            val clock = TestTimeSource()
            val armed = AtomicInt(0)
            kernel.afterSubmit.value = { taken -> if (armed.value == 1 && taken > 0) clock += 2.seconds }
            withKernel(kernel) { engine ->
                withSockets { near, _ ->
                    memScoped {
                        val buffer = alloc<LongVar>()
                        val (userData, deferred) = engine.registerOperation()
                        val received =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                engine.submitRegistered(
                                    userData,
                                    deferred,
                                    expiryAfter(1.seconds, clock),
                                ) { sqe -> io_uring_prep_recv(sqe, near, buffer.ptr, 8uL, 0) }
                            }
                        assertEquals(0, nop(engine))
                        armed.value = 1
                        engine.cancelOperation(userData)
                        val ended = withTimeout(WAIT) { received.await() }
                        assertTrue(ended is RingCompletion.Kernel && ended.result == -ECANCELED, "$ended after ${kernel.events}")
                    }
                }
            }
        }

    // ── what a turn does that nothing else showed ──

    /** An operation that ended no longer has a deadline, so no wait is cut short for it later. */
    @Test
    fun aDeadlineEndsWithItsOperation() =
        onAFreshRing {
            withEnds({ pipe(it) }) { readEnd, writeEnd ->
                val parked =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        IoUringManager.submitAndWait(expiryAfter(1.hours, TimeSource.Monotonic)) { sqe, _ -> park(readEnd, sqe) }
                    }
                assertEquals(0, nop())
                assertEquals(0, nop())
                assertEquals(1, IoUringManager.engine.deadlinesArmed)
                memScoped { check(write(writeEnd, alloc<LongVar>().ptr, 1uL) == 1L) }
                assertEquals(POLLIN, assertIs<RingCompletion.Kernel>(withTimeout(WAIT) { parked.await() }).result)
                assertEquals(0, nop())
                assertEquals(0, IoUringManager.engine.deadlinesArmed, "the loop still holds the deadline of an operation that ended")
            }
        }

    /** What a preparation wrote into its entry before it threw never reaches the kernel: here a poll that would answer with its own number. */
    @Test
    fun anEntryAPreparationLeftHalfFilledDoesNothing() =
        onAFreshRing {
            val kernel = ScriptedKernel()
            val strayed = AtomicInt(0)
            kernel.onCompletion.value = { userData, _ -> if (userData == STRAY) strayed.incrementAndGet() }
            withKernel(kernel) { engine ->
                withEnds({ pipe(it) }) { readEnd, writeEnd ->
                    val thrown =
                        assertFailsWith<IllegalStateException> {
                            withTimeout(WAIT) {
                                engine.submitAndWait { sqe, _ ->
                                    park(readEnd, sqe)
                                    io_uring_sqe_set_data64(sqe, STRAY.toULong())
                                    error("not this one")
                                }
                            }
                        }
                    assertEquals("not this one", thrown.message)
                    memScoped { check(write(writeEnd, alloc<LongVar>().ptr, 1uL) == 1L) }
                    assertEquals(0, nop(engine))
                    assertEquals(0, nop(engine))
                    assertEquals(0, strayed.value, "the poll the preparation left in its entry went to the kernel")
                }
            }
        }

    /**
     * The kernel takes nothing and the submission queue is full, so a deadline that passes finds no room for its cancel. From then until the
     * kernel has taken that cancel, no wait of the loop is a long one, also when the kernel takes entries again and there is nothing else to do.
     */
    @Test
    fun aLoopThatOwesACancelWaitsNoLongerThanAMoment() =
        onAFreshRing {
            // A kernel before 6.0, which has no cancel but the entry.
            val kernel = ScriptedKernel().apply { cancelNowAnswer.value = -EINVAL }
            val clock = TestTimeSource()
            val longest = AtomicLong(0L)
            withKernel(kernel) { engine ->
                withEnds({ pipe(it) }) { readEnd, _ ->
                    val overdue =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            engine.submitAndWait(expiryAfter(1.seconds, clock)) { sqe, _ -> park(readEnd, sqe) }
                        }
                    assertEquals(0, nop(engine))
                    kernel.failSubmits(0, ScriptedKernel.FOREVER)
                    repeat(engine.queueDepth + 100) {
                        launch(start = CoroutineStart.UNDISPATCHED) { engine.submitAndWait { sqe, _ -> park(readEnd, sqe) } }
                    }
                    // The ring is full before the deadline passes: a cancel that found room would then be the loop's doing, not a race with the queue.
                    kernel.awaitAWaitWhen { engine.submissionsPrepared >= engine.queueDepth - 1 }
                    val turnsDone = CompletableDeferred<Unit>()
                    val target = kernel.waitCalls.value + 3
                    kernel.onWait.value = { calls ->
                        if (kernel.cancelsTaken.value == 0) longest.value = maxOf(longest.value, kernel.lastWaitNanos.value)
                        if (calls >= target) turnsDone.complete(Unit)
                    }
                    clock += 2.seconds
                    withTimeout(WAIT) { turnsDone.await() }
                    assertFalse(overdue.isCompleted, "the cancel found room while the kernel took nothing")
                    assertEquals(0, kernel.cancelsTaken.value)
                    // Every call of the turn that is running still fails, its cancel's included: the kernel takes entries again from the next turn on.
                    kernel.failThroughTurn.value = engine.loopTurns
                    kernel.submitFailures.value = 0
                    assertEquals(RingCompletion.DeadlineExpired, withTimeout(WAIT) { overdue.await() })
                    assertEquals(1, kernel.cancelsTaken.value)
                    assertTrue(longest.value in 1L..1_000_000L, "the loop waited ${longest.value} ns with a cancel still owed")
                    engine.cleanup()
                }
            }
        }

    // ── a ring kept for an operation ──

    /** A socket opened while the ring waits for an operation to end keeps the ring: its own last close asks for the release again. */
    @Test
    fun aRingKeptForAnOperationStaysWhileASocketIsOpen() =
        onAFreshRing {
            val kernel = ScriptedKernel()
            val judged = CompletableDeferred<Unit>()
            withKernel(kernel) { engine ->
                withEnds({ pipe(it) }) { readEnd, writeEnd ->
                    val first = engine.onSocketOpened()
                    val waitsAtEnd = AtomicInt(Int.MAX_VALUE)
                    kernel.onWait.value = { calls -> if (calls > waitsAtEnd.value) judged.complete(Unit) }
                    CoroutineScope(Dispatchers.Unconfined).launch {
                        engine.submitAndWait { sqe, _ -> park(readEnd, sqe) }
                        // On the loop's thread, in the turn the operation ended: the next wait begins after the loop judged the ring.
                        waitsAtEnd.value = kernel.waitCalls.value
                    }
                    assertEquals(0, nop(engine))
                    val life = assertIs<PollerState.Running>(engine.pollerState)
                    first.close()
                    assertEquals(1, engine.liveRings, "the ring went under an operation in flight")
                    val second = engine.onSocketOpened()
                    memScoped { check(write(writeEnd, alloc<LongVar>().ptr, 1uL) == 1L) }
                    withTimeout(WAIT) {
                        select {
                            judged.onAwait { }
                            life.ended.onAwait { fail("the ring went while a socket was open") }
                        }
                    }
                    second.close()
                    withTimeout(WAIT) { life.ended.await() }
                    assertEquals(0, engine.liveRings)
                }
            }
        }

    private suspend fun receiveWithHook(
        engine: IoUringEngine,
        hook: (Int) -> Unit,
    ) = withSockets { near, far ->
        memScoped {
            val buffer = alloc<LongVar>().apply { value = 0L }
            check(write(far, buffer.ptr, 8uL) == 8L)
            withTimeout(WAIT) {
                engine.submitAndWait(expiryAfter(WAIT, TimeSource.Monotonic), onCompleted = hook) { sqe, _ ->
                    io_uring_prep_recv(sqe, near, buffer.ptr, 8uL, 0)
                }
            }
        }
    }

    private companion object {
        val WAIT = 10.seconds
        const val STRAY = 777L
    }
}
