package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A recorded body that runs past its stall bound with a connection open writes that connection's flight ring and
 * operation trail at both ends, read by whoever holds each end, while the body still runs.
 */
class CoreStallEvidenceTests {
    private val directory = Files.createTempDirectory(keep, "run-").toFile()

    private companion object {
        /**
         * Under the build's own core-flight directory (the one CI uploads on failure), in a parent cleared once when
         * the class loads: each test gets a fresh subdirectory that survives it, so a failing test's bundle is kept.
         */
        val keep: java.nio.file.Path =
            File(System.getProperty("core.flight.dir") ?: System.getProperty("java.io.tmpdir"), "CoreStallEvidenceTests-evidence")
                .also {
                    it.deleteRecursively()
                    it.mkdirs()
                }.toPath()
    }

    private val settings = listOf("core.flight.dir", "core.flight.root", "core.flight.stall")
    private val before = settings.associateWith { System.getProperty(it) }

    @BeforeTest
    fun into() {
        System.setProperty("core.flight.dir", directory.path)
        System.setProperty("core.flight.root", directory.path)
        System.setProperty("core.flight.stall", "1")
        // The manifest exists before the watch's line does, as it does between the append's create and its write (seen
        // on Windows JDK 25): only a whole line says the watch has written.
        File(directory, "manifest.jsonl").createNewFile()
    }

    @AfterTest
    fun back() {
        for ((key, value) in before) if (value == null) System.clearProperty(key) else System.setProperty(key, value)
        // The directory stays: a failing run's bundle is what CI uploads from build/core-flight.
    }

    @Test
    fun aStalledBodyWritesEachLiveConnectionsRingAtBothEnds() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreStallEvidenceTests::class) {
                withCoreEchoServer(realClock) { server ->
                    val loops = LoopSet(1, clock = realClock, stack = testNetStack)
                    try {
                        val client = withContext(Dispatchers.IO) { connectCore(realClock, server.port, loops = loops) }
                        val manifest = File(directory, "manifest.jsonl")
                        // The watch's append ends with its newline, and creates the file before it writes the line.
                        withTimeout(30.seconds) { while (!manifest.readText().endsWith("\n")) delay(10.milliseconds) }
                        val line = manifest.readLines().single()
                        assertTrue("\"stalled\":\"+1s\"" in line, line)
                        val written = File(directory, "CoreStallEvidenceTests").listFiles().orEmpty().map { it.name }
                        for (side in listOf("client", "server")) {
                            val live = written.single { it.contains(".stalled.live-$side-") }
                            val text = File(directory, "CoreStallEvidenceTests/$live").readText()
                            val ring = "DGRAM_IN" in text && "DGRAM_OUT" in text
                            assertTrue(ring, "$live holds the ring the connection's holder read: $text")
                        }
                        client.connection.close(QuicError.NoError)
                    } finally {
                        loops.close()
                    }
                }
            }
        }
}
