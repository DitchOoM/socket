package com.ditchoom.quic.quiche

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.bytes
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.edge.serveByItsRule
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The interop endpoint's client against its server over loopback, both on the core, for every test the runner hands
 * them: the endpoint pair the interop lanes run, proved here without the runner. Each test downloads its files and
 * compares them byte for byte; `resumption` and `zerortt` say how the second handshake went, and the migrating
 * transfer makes every one of its moves.
 */
class QuicInteropEndpointPairTests {
    @Test
    fun handshakeDownloadsItsFile() {
        pair("handshake", sizes = listOf(1_000))
    }

    @Test
    fun transferDownloadsEveryFile() {
        pair("transfer", sizes = listOf(2_000_000, 3_000_000, 10))
    }

    @Test
    fun multiconnectMakesAConnectionPerFile() {
        pair("multiconnect", sizes = listOf(1_000, 2_000, 3_000))
    }

    @Test
    fun resumptionResumesTheSecondConnection() {
        val out = pair("resumption", sizes = listOf(1_000, 2_000))
        assertTrue("resumption=Resumed(" in out, "the second connection did not resume: $out")
    }

    @Test
    fun zerorttSendsTheRequestsAsEarlyDataTheServerAccepts() {
        val out = pair("zerortt", sizes = listOf(1_000, 2_000, 3_000))
        assertTrue("resumption=Resumed(earlyData=Accepted)" in out, "0-RTT was not accepted: $out")
    }

    @Test
    fun theMigratingTransferMakesEveryMove() {
        val out = pair("transfer", sizes = listOf(10_000_000, 10_000_000), params = "migrate=active")
        // The readers hold at each move's threshold, 0.9 MB apart, until the move is made: 20 MB passes all ten, however
        // fast loopback carries them. The gate reads it as at least one move, and every move made.
        val summary = out.lineSequence().single { it.startsWith("MIGRATION-SUMMARY") }
        val attempted = Regex("attempted=(\\d+)").find(summary)!!.groupValues[1].toInt()
        val succeeded = Regex("succeeded=(\\d+)").find(summary)!!.groupValues[1].toInt()
        assertTrue(attempted == 10 && succeeded == attempted, "moves: $out")
    }

    /** Serves files of [sizes] and runs the client's [test] against them; answers what the client printed. */
    private fun pair(
        test: String,
        sizes: List<Int>,
        params: String = "",
    ): String =
        recordedBlocking(Dispatchers.IO) {
            val root = Files.createTempDirectory("interop-pair").toFile()
            val www = root.resolve("www").apply { mkdirs() }
            val downloads = root.resolve("downloads")
            val files = sizes.mapIndexed { i, size -> "file$i.bin" to Random(i).nextBytes(size) }
            files.forEach { (name, bytes) -> www.resolve(name).writeBytes(bytes) }
            val options =
                interopBaseOptions().forServer().withEarlyDataRule(
                    if (test == "zerortt" ||
                        test == "resumption"
                    ) {
                        EarlyDataRule.Accepted
                    } else {
                        EarlyDataRule.Refused
                    },
                )
            val printed = ByteArrayOutputStream()
            val served =
                serveByItsRule(
                    BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                    platformTlsConfig(),
                    options,
                    memory = leakedMemory(),
                ) { listener ->
                    val serving =
                        launch {
                            listener.serve {
                                val it = this
                                serveInteropConnection(it, www)
                            }
                        }
                    val requests = files.joinToString(" ") { (name, _) -> "https://127.0.0.1:${listener.port.number}/$name" }
                    val host =
                        PairHost(
                            mapOf(
                                "TESTCASE" to test,
                                "REQUESTS" to requests,
                                "DOWNLOADS" to downloads.path,
                                "CLIENT_PARAMS" to params,
                            ),
                        )
                    val code = capturing(printed) { withTimeout(WAIT) { runInteropClient(host) } }
                    serving.cancel()
                    code
                }
            val out = printed.toString()
            assertEquals(0, assertIsServing(served).value, "the client failed: $out")
            files.forEach { (name, bytes) -> assertContentEquals(bytes, downloads.resolve(name).readBytes(), "$name differs") }
            root.deleteRecursively()
            out
        }

    private fun <T> assertIsServing(served: QuicServe<T>): QuicServe.Serving<T> =
        when (served) {
            is QuicServe.Serving -> served
            is QuicServe.NotServing -> throw AssertionError("not serving: $served")
        }

    /** Runs [block] with standard output copied into [into] as well. */
    private suspend fun <T> capturing(
        into: ByteArrayOutputStream,
        block: suspend () -> T,
    ): T {
        val original = System.out
        val tee =
            PrintStream(
                object : java.io.OutputStream() {
                    override fun write(b: Int) {
                        original.write(b)
                        synchronized(into) { into.write(b) }
                    }
                },
                true,
            )
        System.setOut(tee)
        try {
            return block()
        } finally {
            System.setOut(original)
        }
    }

    private class PairHost(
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

        override fun flushOutput() = System.out.flush()
    }

    private companion object {
        val WAIT = 60.seconds
    }
}
