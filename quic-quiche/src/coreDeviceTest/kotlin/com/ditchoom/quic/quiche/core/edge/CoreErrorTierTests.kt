package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.writeFully
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.failure
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The `Error` tiers on a core connection, on the JVM: an `Error` of the library's own processing, and the machine's wherever it is thrown, is not
 * contained. It ends the connection and is reported on the thread it was thrown on, the loop's or a caller's, through that thread's uncaught-error handler.
 */
class CoreErrorTierTests {
    @Test
    fun anErrorFromConnectionProcessingIsNotContained() =
        withFailureRig { rig ->
            val planted = PlantedError()
            val reported =
                reportedOnTheLoop {
                    rig.conn.submit(ThrowingWork(planted))
                    val end = assertIs<ConnEnd.LoopFailed>(rig.ended())
                    assertSame(planted, end.loop.failure)
                }
            assertSame(planted, reported, "the Error was reported on the loop's thread, not contained")
        }

    /** The loop stops, and the read it was in the middle of is told: it waited for ever, and no cancellation let it go. */
    @Test
    fun aMachineErrorInAnOperationIsToldToItsCallerBeforeItStopsTheLoop() {
        val planted = object : VirtualMachineError("planted in a stream operation") {}
        val factory = ThrowingFactory(planted)
        // Under this rule no caller enters the connection: the attempt is always the loop's.
        withFailureRig(sends = listOf(SendRule.ByLoop), factory = factory) { rig ->
            val stream = rig.connection.openStream()
            val reported =
                reportedOnTheLoop {
                    factory.armed = true
                    val failure =
                        try {
                            stream.writeFully(oneByte(), 10.seconds)
                            runCatching { stream.read(Duration.INFINITE) }.exceptionOrNull()
                        } finally {
                            factory.armed = false
                        }
                    assertTrue(generateSequence(failure) { it.cause }.any { it === planted }, "the caller got it: $failure")
                    assertIs<ConnEnd.LoopFailed>(rig.ended())
                }
            assertSame(planted, reported)
            // The byte that came is kept for the next read, as after every end; once it was asked for, the memory is back.
            runCatching { stream.read(10.seconds) { } }.let { }
            assertEquals(0, factory.unfreed(), "the buffer of the read that was told is given back")
        }
    }

    @Test
    fun anErrorInsideACallerEndsThatConnectionIsReportedAndTheCallerLeaves() =
        withFailureRig(
            sends = listOf(SendRule.InPlace),
        ) { rig ->
            val planted = PlantedError()
            val reported = CompletableFuture<Throwable>()
            runOnAReportingCaller(rig, reported) { OnACaller(planted) }

            val end = assertIs<ConnEnd.CallerFailed>(rig.ended())
            assertSame(planted, end.thrown.throwable)
            assertSame(planted, reported.get(5, TimeUnit.SECONDS), "the Error was reported on the caller's thread")
            val later = LateWork()
            rig.conn.submit(later, CallerPlace.MayEnter)
            assertEquals(1, withTimeout(5.seconds) { later.gone.await() }, "the caller left: later work is answered as gone")
            assertTrue(rig.runOnLoop() > 0, "the loop kept running")
        }

    private fun oneByte() =
        BufferFactory.deterministic().allocate(1.bytes).apply {
            writeByte(1)
            resetForRead()
        }

    /** [runOnACaller] on threads whose uncaught `Error` is completed into [reported]. */
    private suspend fun runOnAReportingCaller(
        rig: FailureRig,
        reported: CompletableFuture<Throwable>,
        make: () -> OnACaller,
    ) {
        repeat(100) {
            val work = make()
            val caller = Thread { rig.conn.submit(work, CallerPlace.MayEnter) }
            caller.setUncaughtExceptionHandler { _, error -> reported.complete(error) }
            caller.start()
            caller.join(10_000)
            withTimeout(10.seconds) { work.settled.await() }
            if (work.ranOnACaller) return
        }
        throw AssertionError("the work never ran on a caller")
    }
}

private class PlantedError : Error()

/**
 * Runs [body] with the process's default uncaught-exception handler replaced, and answers what a loop thread reported
 * through it: an `Error` is not contained, and on Android the default handler would end the test process.
 */
private suspend fun reportedOnTheLoop(body: suspend () -> Unit): Throwable {
    val reported = CompletableFuture<Throwable>()
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
        if (thread.name.startsWith(LOOP_THREAD)) reported.complete(error) else previous?.uncaughtException(thread, error)
    }
    try {
        body()
        return reported.get(5, TimeUnit.SECONDS)
    } finally {
        Thread.setDefaultUncaughtExceptionHandler(previous)
    }
}
