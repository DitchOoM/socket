package com.ditchoom.socket.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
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
            val withFiles =
                cancelledBetweenTheLaneAndTheResume {
                    JcaPeerCertificateBackend.withPemFiles(text("certificate"), text("private key")) { awaitCancellation() }
                }
            assertTrue(withFiles.isCancelled, "the call ends cancelled")
            assertEquals(emptySet(), pemFilesInTemp() - before, "every file the lane created is removed")
        }

    /**
     * The lane ends the block before its caller suspends on it, the order a loaded runner can take: `withContext`
     * then returns on the caller's own turn and dispatches no resume, and the call is cancelled past the lane.
     */
    @Test
    fun aCallWhoseLaneEndsBeforeItsCallerSuspendsEndsCancelled() =
        recordedBlocking {
            val call =
                cancelledBetweenTheLaneAndTheResume {
                    withContext(EndsBeforeItsCallerSuspends) {}
                    awaitCancellation()
                }
            assertTrue(call.isCancelled, "the call ends cancelled")
        }

    /**
     * Runs [call] on a caller's dispatcher run by hand: the call hands its block to the lane, the lane ends it and hands
     * the resume back, and the cancel lands between the two, which is the order a prompt cancellation of a real caller
     * can take.
     */
    private suspend fun CoroutineScope.cancelledBetweenTheLaneAndTheResume(call: suspend () -> Unit): Job {
        val caller = ManualDispatcher()
        val job = Job()
        val running = launch(caller + job, start = CoroutineStart.DEFAULT) { call() }
        caller.runNext() // starts the call: its block is handed to the lane
        val resume = caller.next() // the lane ended the block and handed the resume back
        job.cancel()
        resume.run()
        while (!running.isCompleted) caller.runNext()
        return running
    }

    private fun text(content: String): ReadBuffer =
        BufferFactory.deterministic().allocate(content.length).apply {
            writeString(content, Charset.UTF8)
            resetForRead()
        }

    private fun pemFilesInTemp(): Set<String> =
        File(System.getProperty("java.io.tmpdir"))
            .listFiles()
            .orEmpty()
            .map { it.name }
            .filter { it.startsWith("ditchoom-peer-") }
            .toSet()

    /** A dispatcher whose tasks run only when the test runs them, in the order they were dispatched. */
    private class ManualDispatcher : CoroutineDispatcher() {
        private val tasks = Channel<Runnable>(Channel.UNLIMITED)

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            tasks.trySend(block)
        }

        suspend fun next(): Runnable = withTimeout(WAIT) { tasks.receive() }

        suspend fun runNext() = next().run()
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
