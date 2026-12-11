package com.ditchoom.quic.quiche

import com.ditchoom.buffer.writeString
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.quic.receive
import com.ditchoom.quic.trySend
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A caller cancelled while its PEM files are written on the setup lane leaves no file behind, the private key's least
 * of all: a file the lane created is removed whatever the caller's resume does.
 */
class PemFilesCancellationTests {
    @Test
    fun aCallerCancelledWhileItsFilesAreWrittenLeavesNoFileBehind() =
        recordedBlocking {
            val before = pemFilesInTemp()
            // The lane holds the key's write until the caller has suspended on it, so the lane's end reaches the caller
            // as a dispatched resume and the cancel lands between the two.
            val keyWrite = LaneGate()
            val ended =
                try {
                    cancelledAfterTheLane(letTheLaneEnd = keyWrite::open) { pastTheLane ->
                        JcaPeerCertificateBackend.withPemFiles(text("certificate"), keyWrite.holding(text("private key"))) {
                            pastTheLane.complete(Unit)
                            awaitCancellation()
                        }
                    }
                } finally {
                    keyWrite.open()
                }
            assertIs<Turn.Resumed>(
                ended.turn,
                "the gate held the key's write until the caller suspended on the lane, so the lane's end must reach " +
                    "the caller as a dispatched resume",
            )
            assertTrue(ended.call.isCancelled, "the call ends cancelled")
            assertEquals(emptySet(), pemFilesInTemp() - before, "every file the lane created is removed")
        }

    /**
     * The lane ends the block before its caller suspends on it, the order a loaded runner can take: `withContext`
     * then returns on the caller's own turn and dispatches no resume, and the call is cancelled past the lane.
     */
    @Test
    fun aCallWhoseLaneEndsBeforeItsCallerSuspendsEndsCancelled() =
        recordedBlocking {
            val ended =
                cancelledAfterTheLane(letTheLaneEnd = {}) { pastTheLane ->
                    withContext(EndsBeforeItsCallerSuspends) {}
                    pastTheLane.complete(Unit)
                    awaitCancellation()
                }
            assertIs<Turn.ReturnedOnItsOwnTurn>(ended.turn, "a lane that ends first hands no resume back")
            assertTrue(ended.call.isCancelled, "the call ends cancelled")
        }

    /**
     * Runs [call] on a caller's dispatcher run by hand: the call hands a block to the lane, [letTheLaneEnd] lets the lane
     * end it, and the caller is cancelled once the lane's end reached it, by whichever of the two ways it took: a
     * resume dispatched to the caller, cancelled before it runs, or the call passing the lane on its own turn, which it
     * reports through its `pastTheLane`.
     */
    private suspend fun CoroutineScope.cancelledAfterTheLane(
        letTheLaneEnd: () -> Unit,
        call: suspend (pastTheLane: CompletableDeferred<Unit>) -> Unit,
    ): Ended {
        val caller = ManualDispatcher()
        val job = Job()
        val pastTheLane = CompletableDeferred<Unit>()
        val running = launch(caller + job) { call(pastTheLane) }
        caller.runStart()
        letTheLaneEnd()
        val turn = caller.turnAfterTheLane(pastTheLane)
        job.cancel()
        when (turn) {
            is Turn.Resumed -> turn.resume.run()
            is Turn.ReturnedOnItsOwnTurn -> Unit
        }
        caller.runUntilEnded(this, running)
        return Ended(running, turn)
    }

    private class Ended(
        val call: Job,
        val turn: Turn,
    )

    /** How the lane's end reached its caller. */
    private sealed interface Turn {
        /** The caller had suspended on the lane: the lane dispatched [resume] to the caller's dispatcher. */
        class Resumed(
            val resume: Runnable,
        ) : Turn

        /** The lane ended the block before the caller suspended on it: the call went on without a resume. */
        data object ReturnedOnItsOwnTurn : Turn
    }

    private fun text(content: String): ReadBuffer =
        BufferFactory.deterministic().allocate(content.length.bytes).apply {
            writeString(content)
            resetForRead()
        }

    private fun pemFilesInTemp(): Set<String> =
        File(System.getProperty("java.io.tmpdir"))
            .listFiles()
            .orEmpty()
            .map { it.name }
            .filter { it.startsWith("ditchoom-peer-") }
            .toSet()

    /** Holds the lane's reads of a content until the test [open]s it: the lane's worker blocks, as on a slow disk. */
    private class LaneGate {
        private val opened = CountDownLatch(1)

        fun open() = opened.countDown()

        fun holding(content: ReadBuffer): ReadBuffer = Held(content, opened)

        private class Held(
            private val real: ReadBuffer,
            private val opened: CountDownLatch,
        ) : ReadBuffer by real {
            override fun position(): Int = real.position().also { opened.await() }

            override fun limit(): Int = real.limit().also { opened.await() }

            override fun remaining(): Int = real.remaining().also { opened.await() }
        }
    }

    /** A dispatcher whose tasks run only when the test runs them, in the order they were dispatched. */
    private class ManualDispatcher : CoroutineDispatcher() {
        private val tasks = Channel<Runnable>(Channel.UNLIMITED)

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks.trySend(block)
        }

        /** Runs the call's start, which `launch` dispatched before returning. */
        suspend fun runStart() =
            (
                withTimeoutOrNull(WAIT) { tasks.receive() }
                    ?: fail("step: the call's start; waiting: the test; not woken: `launch` dispatched no start task")
            ).run()

        /** The lane's end as it reached the caller: a resume dispatched here, or the call past the lane on its own. */
        suspend fun turnAfterTheLane(pastTheLane: Deferred<Unit>): Turn =
            withTimeoutOrNull(WAIT) {
                select {
                    tasks.onReceive { Turn.Resumed(it) }
                    pastTheLane.onAwait { Turn.ReturnedOnItsOwnTurn }
                }
            } ?: fail(
                "step: the call handed its block to the setup lane and the lane was let end it; waiting: the test, " +
                    "$WAIT, for the caller's resume or for the call to pass the lane; not woken: the lane neither " +
                    "dispatched a resume to the caller nor returned the call",
            )

        /** Runs every task dispatched from now until [call] ends: the cancelled call's removal and its last resumes. */
        suspend fun runUntilEnded(
            scope: CoroutineScope,
            call: Job,
        ) {
            val runner = scope.launch { for (task in tasks) task.run() }
            try {
                withTimeoutOrNull(WAIT) { call.join() }
                    ?: fail(
                        "step: the cancelled call removing its files; waiting: the test, $WAIT, for the call to end; " +
                            "not woken: the setup lane's removal never handed the caller its resume",
                    )
            } finally {
                runner.cancel()
            }
        }
    }

    /**
     * A lane that ends every block before its caller can suspend on it: the block runs to its end on a thread of its own
     * while the dispatching caller waits for that thread.
     */
    private object EndsBeforeItsCallerSuspends : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            val lane = Thread(block, "lane-ending-first")
            lane.start()
            lane.join()
        }
    }

    private companion object {
        val WAIT = 10.seconds
    }
}
