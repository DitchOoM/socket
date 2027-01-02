@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(
    com.ditchoom.transport.InternalSocketApi::class,
    ExperimentalSansIoApi::class,
    com.ditchoom.sansio.RecordsRealBytes::class,
)

package com.ditchoom.testkit.app

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.RecordingNetwork
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.connect
import com.ditchoom.testkit.fault.FaultSchedule
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connect
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** How a recorded connection ended is played by the peer as it ended: a lost link with its reason, a peer's reset. */
class TcpEndsTests {
    private suspend fun kotlinx.coroutines.test.TestScope.record(
        serve: suspend com.ditchoom.tcp.TcpConnection.() -> Unit,
        app: suspend (FakeNetwork, com.ditchoom.tcp.TcpConnection) -> Unit,
    ): PlatformBuffer {
        val net = FakeNetwork(this)
        net.host("ends.test") {
            launch {
                val _ =
                    net.bindTcp(BindTo.anyAddress(Port(9000)), ServerTls.Plaintext, config = net.config()) {
                        serve { serve() }
                    }
            }
        }
        val recorder = Recorder<FromStart>(1.MiB, WhenFull.Stop)
        val recording = RecordingNetwork.over(net, recorder)
        val socket =
            recording.connect(Dial("ends.test", 9000), ClientTls.Plaintext, config = net.config()).fold({
                it
            }, { error("not connected: $it") })
        app(net, socket)
        socket.abort()
        val file = recorder.recording().encode(BufferFactory.managed(), recording.connections(), Began.Unknown, RealBytesOnCi.Allow)
        recorder.release()
        return file
    }

    private suspend fun com.ditchoom.tcp.TcpConnection.endOfReads(): End = readEach { skip() }

    @Test
    fun aLostLinkIsPlayedAsTheSameLoss() =
        runTest {
            lateinit var recordedEnd: End
            val file =
                record({
                    val _ = write { writeText("hi") }
                    delay(5.seconds)
                }) { net, socket ->
                    delay(1.seconds)
                    net.changeNetwork()
                    recordedEnd = socket.endOfReads()
                }
            assertEquals(LossKind.NetworkGone, assertIs<End.Lost>(recordedEnd).why)
            replayApp(recordingOf(file), TcpPeer.Default, realBytes = RealBytes.Allow) {
                val socket =
                    net
                        .connect(
                            Dial("ends.test", 9000),
                            ClientTls.Plaintext,
                            config = config,
                        ).fold({ it }, { error("not connected: $it") })
                val end = socket.endOfReads()
                assertEquals(LossKind.NetworkGone, assertIs<End.Lost>(end).why)
                socket.abort()
            }
            file.freeNativeMemory()
        }

    @Test
    fun aResetByThePeerIsPlayedAsAReset() =
        runTest {
            lateinit var recordedEnd: End
            val file =
                recordWithReset { socket -> recordedEnd = socket.endOfReads() }
            assertIs<End.PeerReset>(recordedEnd)
            replayApp(recordingOf(file), TcpPeer.Default, realBytes = RealBytes.Allow) {
                val socket =
                    net
                        .connect(
                            Dial("ends.test", 9000),
                            ClientTls.Plaintext,
                            config = config,
                        ).fold({ it }, { error("not connected: $it") })
                assertIs<End.PeerReset>(socket.endOfReads())
                socket.abort()
            }
            file.freeNativeMemory()
        }

    /** The server's first send is cut by a reset of the path after two bytes. */
    private suspend fun kotlinx.coroutines.test.TestScope.recordWithReset(
        app: suspend (com.ditchoom.tcp.TcpConnection) -> Unit,
    ): PlatformBuffer =
        record({
            val _ = write { writeText("ok") }
            val _ = write { writeText("never arrives") }
            delay(1.seconds)
        }) { net, socket ->
            net.path(oneWay = 10.milliseconds, faults = FaultSchedule { resetAfter(1) })
            app(socket)
        }
}
