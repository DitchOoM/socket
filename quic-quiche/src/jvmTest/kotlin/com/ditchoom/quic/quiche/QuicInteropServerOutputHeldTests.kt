package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A connection's handlers run on its loop's thread, which only waits in its poller. The interop server prints a line for
 * each request, and a print waits for standard output's lock while another thread is writing (the client of the same
 * process was, in the CI run that failed): that wait on the loop is what the loop guard reports.
 *
 * Forced here: another thread holds standard output's lock, inside a write that waits for a signal, from before the request
 * is made until after the response is downloaded. The server answers the request with the lock held, and its line is written
 * once the lock is let go.
 */
class QuicInteropServerOutputHeldTests {
    @Test
    fun aRequestIsServedWhileAnotherThreadHoldsStandardOutput() {
        val sink = HeldSink()
        recordedBlocking(Dispatchers.IO) {
            val root = Files.createTempDirectory("interop-output-held").toFile()
            try {
                val www = root.resolve("www").apply { mkdirs() }
                val bytes = Random(7).nextBytes(200_000) // three chunks of the server's reads and writes
                www.resolve("file0.bin").writeBytes(bytes)
                val original = System.out
                val stdout = PrintStream(sink, true)
                System.setOut(stdout)
                try {
                    Thread { stdout.println("a line another thread is writing") }.also { it.isDaemon = true }.start()
                    withContext(Dispatchers.IO) { assertTrue(sink.holding.await(30, TimeUnit.SECONDS), "no thread holds standard output") }
                    val served =
                        serveQuicOnCore(
                            BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                            platformTlsConfig(),
                            interopBaseOptions(),
                            memory = leakedMemory(),
                        ) { listener ->
                            val serving = launch { listener.serve { serveInteropConnection(this, www) } }
                            val host =
                                QuietHost(
                                    mapOf(
                                        "TESTCASE" to "transfer",
                                        "REQUESTS" to "https://127.0.0.1:${listener.port.number}/file0.bin",
                                        "DOWNLOADS" to root.resolve("downloads").path,
                                    ),
                                )
                            val code = withTimeout(60.seconds) { runInteropClient(host) }
                            serving.cancel()
                            code
                        }
                    assertEquals(0, (served as QuicServe.Serving).value, "the client failed")
                    assertContentEquals(bytes, root.resolve("downloads/file0.bin").readBytes())
                } finally {
                    sink.release.countDown()
                    System.setOut(original)
                }
                withContext(Dispatchers.IO) { assertTrue(sink.requestLine.await(30, TimeUnit.SECONDS), "the request's line was never written") }
            } finally {
                sink.release.countDown()
                root.deleteRecursively()
            }
        }
        assertTrue("REQUEST session=" in sink.written() && "path=/file0.bin" in sink.written(), sink.written())
    }

    /** Standard output's stream: its first write signals [holding] and waits for [release], inside the stream's lock. */
    private class HeldSink : OutputStream() {
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requestLine = CountDownLatch(1)
        private val text = StringBuffer()

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            holding.countDown()
            release.await()
            text.append(String(b, off, len))
            if ("path=/file0.bin" in text) requestLine.countDown()
        }

        fun written(): String = text.toString()
    }

    private class QuietHost(
        private val env: Map<String, String>,
    ) : InteropHost {
        override fun env(name: String): String = env[name].orEmpty()

        override fun create(path: String): InteropDownload {
            val target = File(path)
            target.parentFile?.mkdirs()
            val out = FileOutputStream(target)
            return object : InteropDownload {
                override fun write(bytes: ByteArray) = out.write(bytes)

                override fun close() = out.close()
            }
        }

        override fun reportError(line: String) = System.err.println(line)

        override fun flushOutput() = Unit
    }
}
