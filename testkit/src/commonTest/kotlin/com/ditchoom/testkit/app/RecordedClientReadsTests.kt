@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.testkit.app

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.tcp.RecordingNetwork
import com.ditchoom.tcp.TcpRecordings
import com.ditchoom.tcp.TcpStep
import com.ditchoom.tcp.TcpWire
import com.ditchoom.tcp.connect
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.transport.TextCodec
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A recording that misses what the app read is worse than none: a replay then waits for nothing and passes. Whichever way the app reads
 * (a block read, a codec read), the bytes it was given are in the recording of its connection.
 */
class RecordedClientReadsTests {
    private suspend fun kotlinx.coroutines.test.TestScope.recordEcho(readIt: suspend (com.ditchoom.tcp.TcpConnection) -> Unit): Long {
        val net = FakeNetwork(this)
        net.host("echo.test") {
            launch {
                val _ =
                    net.bindTcp(BindTo.anyAddress(Port(9100)), net.config()) {
                        serve {
                            val text = read(TextCodec) { t: String -> t }.orReturn { return@serve }
                            write(text, TextCodec).orReturn { return@serve }
                        }
                    }
            }
        }
        val recorder = Recorder<FromStart>(1.MiB, WhenFull.Stop)
        val recording = RecordingNetwork.over(net, recorder)
        val socket = recording.connect(Dial("echo.test", 9100), net.config()).fold({ it }, { error("not connected: $it") })
        val _ = socket.write("hello", TextCodec)
        readIt(socket)
        socket.close()
        val file = recorder.recording().encode(BufferFactory.managed(), recording.connections(), Began.Unknown, RealBytesOnCi.Allow)
        recorder.release()
        val read = RecordingFile.read(file, BufferFactory.managed()) as ReadBack.Replayable
        val client = (0 until read.connections.size).map { read.connections[it] }.first { it.protocol == TcpWire.PROTOCOL }
        val recorded = TcpRecordings.stepsOf(read.recorder.recording(), client.session).filterIsInstance<TcpStep.BytesRead>().sumOf { it.size.toLong() }
        file.freeNativeMemory()
        return recorded
    }

    @Test
    fun aBlockReadOfTheEchoIsInTheRecording() =
        runTest {
            val recorded = recordEcho { socket -> val _ = socket.read { skip() } }
            assertEquals(7L, recorded, "the client read 7 bytes (a 2 byte length and hello)")
        }

    @Test
    fun aCodecReadOfTheEchoIsInTheRecording() =
        runTest {
            val recorded = recordEcho { socket -> val _ = socket.read(TextCodec) { t: String -> t } }
            assertEquals(7L, recorded, "the client read 7 bytes (a 2 byte length and hello)")
        }
}
