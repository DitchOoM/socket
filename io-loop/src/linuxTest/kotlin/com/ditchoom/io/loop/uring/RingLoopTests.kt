@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.io.loop.uring

import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.io.loop.uring.linux.io_uring_prep_poll_add
import com.ditchoom.io.loop.uring.linux.io_uring_prep_recv
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import platform.posix.EBADFD
import platform.posix.ECANCELED
import platform.posix.MSG_DONTWAIT
import platform.posix.POLLIN
import platform.posix.pipe
import platform.posix.recv
import platform.posix.write
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** What a turn of the ring's loop costs, and how the loop ends: each on a ring of its own. */
class RingLoopTests {
    /** Runs [test] on an engine of its own whose rings are made with [flags] and no others, and whose loops ask [kernel]. */
    private suspend fun withRingsOf(
        flags: UInt,
        kernel: RingKernel = RealRingKernel,
        test: suspend (IoUringEngine) -> Unit,
    ) {
        val real = IoUringManager.engine.queueInit
        val engine =
            IoUringEngine(
                kernel,
                { ring, params ->
                    params.pointed.flags = flags
                    real(ring, params)
                },
            )
        (kernel as? ScriptedKernel)?.answersTo(engine)
        try {
            test(engine)
        } finally {
            (kernel as? ScriptedKernel)?.lift()
            engine.cleanup()
        }
    }

    /** Operations that wait, as an idle connection's receive does, with a deadline and without, are not looked at while others run. */
    @Test
    fun aTurnLooksAtNoOperationThatOnlyWaits() =
        onAFreshRing {
            withEnds({ pipe(it) }) { readEnd, _ ->
                repeat(PARKED) { i ->
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        if (i % 2 == 0) {
                            IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_poll_add(sqe, readEnd, POLLIN.toUInt()) }
                        } else {
                            IoUringManager.submitAndWait(expiryAfter(1.hours, TimeSource.Monotonic)) { sqe, _ ->
                                io_uring_prep_poll_add(sqe, readEnd, POLLIN.toUInt())
                            }
                        }
                    }
                }
                repeat(20) { assertEquals(0, nop()) }
                val held = IoUringManager.engine.pendingOperations
                assertTrue(held >= PARKED, "the kernel holds only $held operations")
                assertEquals(0L, IoUringManager.engine.operationsVisited, "operations looked at one by one")
                IoUringManager.cleanup()
            }
        }

    @Test
    fun aDeadlineCostsAFewTurnsHoweverNearItIs() =
        onAFreshRing {
            assertEquals(0, nop())
            withEnds({ pipe(it) }) { readEnd, _ ->
                val before = IoUringManager.engine.loopTurns
                val ended =
                    withTimeout(WAIT) {
                        IoUringManager.submitAndWait(expiryAfter(1900.microseconds, TimeSource.Monotonic)) { sqe, _ ->
                            io_uring_prep_poll_add(sqe, readEnd, POLLIN.toUInt())
                        }
                    }
                assertEquals(0, nop())
                assertEquals(RingCompletion.DeadlineExpired, ended)
                val turns = IoUringManager.engine.loopTurns - before
                assertTrue(turns <= 10, "$turns turns for one deadline")
            }
        }

    /**
     * A caller that is told its receive is over may free the buffer: here it lets the peer write, and nothing may land in it. A ring
     * without deferred task work, as a kernel before 6.1 makes them, completes a receive whether or not anybody asks the ring.
     */
    @Test
    fun aStoppedLoopTellsAReceiverOnlyWhenTheKernelHasLetGoOfItsBuffer() {
        for (flags in listOf(0u, SINGLE_ISSUER or COOP_TASKRUN or DEFER_TASKRUN)) {
            onAFreshRing {
                withRingsOf(flags) { engine ->
                    withSockets { near, far ->
                        memScoped {
                            val buffer = alloc<LongVar>().apply { value = 0L }
                            val sent = alloc<LongVar>().apply { value = 42L }
                            val told = CompletableDeferred<Pair<Int, Long>>()
                            CoroutineScope(Dispatchers.Unconfined).launch {
                                val result = engine.submitAndWait { sqe, _ -> io_uring_prep_recv(sqe, near, buffer.ptr, 8uL, 0) }
                                check(write(far, sent.ptr, 8uL) == 8L)
                                val left = alloc<LongVar>()
                                told.complete(result to recv(near, left.ptr, 8uL, MSG_DONTWAIT))
                            }
                            assertEquals(0, nop(engine))
                            engine.cleanup()
                            val (result, stillThere) = withTimeout(WAIT) { told.await() }
                            assertEquals(-ECANCELED, result)
                            assertEquals(0L, buffer.value, "the kernel wrote into the buffer of a caller that was told its receive is over")
                            assertEquals(8L, stillThere, "the bytes are still the socket's")
                        }
                    }
                }
            }
        }
    }

    /** As UDP's close is: a wake-up nobody waits for, then the last seat, both before the loop's next turn. */
    @Test
    fun theLastCloseThatCameWithAWakeUpLetsTheRingGo() =
        onAFreshRing {
            assertEquals(0, IoUringManager.activeSockets, "a socket another test opened is still counted")
            val seat = IoUringManager.onSocketOpened()
            val life =
                onTheLoopsThread {
                    IoUringManager.submitNoWaitUnsafe { sqe -> io_uring_prep_nop(sqe) }
                    IoUringManager.engine.pollerState.also { seat.close() }
                }
            withTimeout(WAIT) { assertIs<PollerState.Running>(life).ended.await() }
            assertEquals(0, IoUringManager.liveRings)
        }

    /** The closer is not held up by somebody else's operation, and the ring goes when that one is over, without a second ask. */
    @Test
    fun aRingKeptForAnOperationGoesWhenThatIsOver() =
        onAFreshRing {
            withEnds({ pipe(it) }) { readEnd, writeEnd ->
                val seat = IoUringManager.onSocketOpened()
                val waiting =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_poll_add(sqe, readEnd, POLLIN.toUInt()) }
                    }
                assertEquals(0, nop())
                val life = assertIs<PollerState.Running>(IoUringManager.engine.pollerState)
                seat.close()
                assertEquals(1, IoUringManager.liveRings, "the ring went under an operation in flight")
                memScoped { check(write(writeEnd, alloc<LongVar>().ptr, 1uL) == 1L) }
                assertEquals(POLLIN, withTimeout(WAIT) { waiting.await() })
                withTimeout(WAIT) { life.ended.await() }
                assertEquals(0, IoUringManager.liveRings)
            }
        }

    /** A disabled ring answers every enter with EBADFD, as a seccomp profile without io_uring_enter answers with EPERM. */
    @Test
    fun aRingThatIsRefusedForGoodFailsItsCallersTypedAndDoesNotSpin() =
        onAFreshRing {
            val kernel = ScriptedKernel().apply { liftAfterRefusals.value = SLEEPS_BEFORE_GIVING_UP.size + 5 }
            withRingsOf(R_DISABLED, kernel) { engine ->
                val before = engine.loopTurns
                val refused = assertFailsWith<IoUringFailure> { nop(engine) }
                assertEquals(EBADFD, refused.errno)
                assertTrue("io_uring_enter" in refused.message.orEmpty(), "${refused.message}")
                assertEquals(SLEEPS_BEFORE_GIVING_UP, kernel.pauses, "the sleeps between the refusals")
                assertEquals(
                    SLEEPS_BEFORE_GIVING_UP.size + 1L,
                    engine.loopTurns - before,
                    "a turn for every sleep, and the one that gave up",
                )
            }
            assertEquals(0, nop(), "the next ring works")
        }

    @Test
    fun aPreparationThatThrowsFailsItsOwnCallerAlone() =
        onAFreshRing {
            withEnds({ pipe(it) }) { readEnd, writeEnd ->
                val other =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_poll_add(sqe, readEnd, POLLIN.toUInt()) }
                    }
                val thrown =
                    assertFailsWith<IllegalStateException> {
                        withTimeout(WAIT) { IoUringManager.submitAndWait { _, _ -> error("not this one") } }
                    }
                assertEquals("not this one", thrown.message)
                memScoped { check(write(writeEnd, alloc<LongVar>().ptr, 1uL) == 1L) }
                assertEquals(POLLIN, withTimeout(WAIT) { other.await() })
            }
        }

    /** What runs on the loop when bytes arrived is an app's decoder: its exception is its own reader's. */
    @Test
    fun aCompletionHookThatThrowsFailsItsOwnCallerAlone() =
        onAFreshRing {
            assertFailsWith<IllegalStateException> { receiveWithHook { error("a decoder") } }
            assertEquals(0, nop())
        }

    /** An Error ends the loop, as it does on the selector and epoll loops: every caller is told, and the next operation has a new loop. */
    @Test
    fun anErrorInACompletionHookEndsTheLoopWithEveryCallerTold() =
        onAFreshRing {
            withEnds({ pipe(it) }) { readEnd, _ ->
                val other =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        assertFailsWith<IoUringFailure> {
                            IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_poll_add(sqe, readEnd, POLLIN.toUInt()) }
                        }
                    }
                assertFailsWith<NotImplementedError> { receiveWithHook { TODO("a decoder") } }
                assertTrue("a decoder" in withTimeout(WAIT) { other.await() }.message.orEmpty(), "the failure names what ended the loop")
                assertEquals(0, nop())
            }
        }

    private suspend fun receiveWithHook(hook: (Int) -> Unit) =
        withSockets { near, far ->
            memScoped {
                val buffer = alloc<LongVar>().apply { value = 0L }
                check(write(far, buffer.ptr, 8uL) == 8L)
                withTimeout(WAIT) {
                    IoUringManager.submitAndWait(expiryAfter(WAIT, TimeSource.Monotonic), onCompleted = hook) { sqe, _ ->
                        io_uring_prep_recv(sqe, near, buffer.ptr, 8uL, 0)
                    }
                }
            }
        }

    private companion object {
        val WAIT = 10.seconds
        const val PARKED = 3000

        // The kernel's IORING_SETUP_* values.
        const val R_DISABLED = 0x40u
        const val COOP_TASKRUN = 0x100u
        const val SINGLE_ISSUER = 0x1000u
        const val DEFER_TASKRUN = 0x2000u
    }
}
