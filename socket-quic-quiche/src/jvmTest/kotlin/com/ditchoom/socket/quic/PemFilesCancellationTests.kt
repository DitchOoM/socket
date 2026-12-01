package com.ditchoom.socket.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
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
            // The caller's own dispatcher, run by hand here: the lane writes the file and hands the resume back to it, and
            // the cancel lands between the two, which is the order a prompt cancellation of a real caller can take.
            val caller = ManualDispatcher()
            val job = Job()
            val withFiles =
                launch(caller + job, start = CoroutineStart.DEFAULT) {
                    JcaPeerCertificateBackend.withPemFiles(text("certificate"), text("private key")) { awaitCancellation() }
                }
            caller.runNext() // starts the call: the certificate's write is handed to the lane
            val resume = caller.next() // the lane wrote the file and handed the resume back
            job.cancel()
            resume.run()
            while (!withFiles.isCompleted) caller.runNext()
            assertTrue(withFiles.isCancelled, "the call ends cancelled")
            assertEquals(emptySet(), pemFilesInTemp() - before, "every file the lane created is removed")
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

    private companion object {
        val WAIT = 10.seconds
    }
}
