@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.testkit.app

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpRecordings
import com.ditchoom.tcp.TcpStep
import com.ditchoom.tcp.TcpWire
import com.ditchoom.testkit.flight.recordingFile
import com.ditchoom.testkit.net.connect
import com.ditchoom.testshared.pathOf
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/** A recorded connection of a file this player does not drive: its other end is the test's own server, which only the test can play. */
private class AcceptedSideIsTheTests : AppPeer {
    override fun plays(protocol: String): Boolean = protocol == TcpWire.ACCEPTED_PROTOCOL

    override fun start(
        file: ReadBack.Replayable,
        run: AppReplay,
    ) = Unit
}

/**
 * `./gradlew replayRecording -Pfile=<a .network.replay.recording of a failed FakeNetwork test>` plays that file here; any other run skips it.
 *
 * It dials the recorded address through a [com.ditchoom.testkit.net.FakeNetwork] with the real [com.ditchoom.tcp.TcpConnection], sends as many
 * bytes as the recording's client sent (their content is not kept), and holds what the connection reads to what the recording's peer sent:
 * the same bytes in count, cut and timed as recorded ([TcpPeer]), on virtual time.
 *
 * What it reproduces of a red run: the real TCP client path reading the recorded stream (a read path bug, a close or reset handling bug).
 * What it cannot: the test's own client or server code (only the test has it: `./gradlew <the test>` in REPRODUCE is that replay), the
 * accepted side of a recording (the bytes the server received are kept, but only the test's server code can consume them), and thread races.
 */
class KeptReplayTests {
    @Test
    fun theKeptNetworkRecordingPlays() {
        val path = System.getProperty("core.replay.file").orEmpty()
        Assume.assumeTrue("no recording was given (-Pfile=<path>)", path.endsWith(".network.replay.recording"))
        val source = recordingFile(pathOf(path))
        val header = File(path).inputStream().use { it.readNBytes(65536).decodeToString() }
        val dialed =
            Regex("""(?m)^connection ${Regex.escape(TcpWire.PROTOCOL)} at (.+):(\d+)$""").find(header)
                ?: error(
                    "the file holds no connection of ${TcpWire.PROTOCOL} that says where it went: ${header.lines().filter {
                        it.startsWith(
                            "connection",
                        )
                    }}",
                )
        val host = dialed.groupValues[1]
        val port = dialed.groupValues[2].toInt()
        val bytes = source.bytes()
        val position = bytes.position()
        val read = RecordingFile.read(bytes, BufferFactory.managed()) as ReadBack.Replayable
        bytes.position(position)
        val steps =
            (0 until read.connections.size)
                .map { read.connections[it] }
                .first { it.protocol == TcpWire.PROTOCOL }
                .let { TcpRecordings.stepsOf(read.recorder.recording(), it.session) }
        val expectedRead = steps.filterIsInstance<TcpStep.BytesRead>().sumOf { it.size.toLong() }
        val toSend = steps.filterIsInstance<TcpStep.BytesWritten>().sumOf { it.size }
        runTest {
            var got = 0L
            replayApp(source, TcpPeer.Default, AcceptedSideIsTheTests(), realBytes = RealBytes.Allow) {
                val socket =
                    net.connect(Dial(host, port), ClientTls.Plaintext, config = config).fold({
                        it
                    }, { error("the recorded address did not connect: $it") })
                try {
                    var left = toSend
                    while (left > 0) {
                        val chunk = minOf(left, 1024L).toInt()
                        val _ = socket.write { writeText("x".repeat(chunk)) }
                        left -= chunk
                    }
                    withTimeoutOrNull(10.minutes) {
                        socket.readEach {
                            got += remaining
                            skip()
                        }
                    }
                } finally {
                    socket.close()
                }
            }
            val same = got == expectedRead
            println(
                "REPLAY RESULT ${if (same) "same" else "DIFFERENT"} (tcp/1 client path at $host:$port): the connection read $got B, the recording's peer sent $expectedRead B; sent $toSend B",
            )
            val marker = System.getProperty("core.replay.marker").orEmpty()
            if (marker.isNotEmpty()) File(marker).also { it.parentFile.mkdirs() }.writeText("played network recording\n")
            assertEquals(expectedRead, got, "the connection read what the recording's peer sent")
        }
    }
}
