@file:OptIn(
    InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.sansio.RecordsRealBytes::class,
)

package com.ditchoom.testkit.app

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.RecordingNetwork
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpRecordings
import com.ditchoom.tcp.TcpStep
import com.ditchoom.tcp.TcpWire
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.connectTcp
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecordingServerSideTests {
    /** A client and a server of one test, both on a RecordingNetwork: the recording holds the dialled end and the accepted end. */
    @Test
    fun theAcceptedEndIsRecordedBesideTheDialledEnd() =
        runTest {
            val net = FakeNetwork(this)
            val recorder = Recorder<FromStart>(4.MiB, WhenFull.Stop)
            val recording = RecordingNetwork.over(net, recorder)
            val config = net.config()
            val bound = CompletableDeferred<Unit>()
            net.host("server.test") {
                launch {
                    recording.bindTcp(BindTo.anyAddress(Port(7100)), ServerTls.Plaintext, config = config) {
                        bound.complete(Unit)
                        serve {
                            readEach {
                                val reply = BufferFactory.Default.allocate(8.bytes)
                                reply.writeText("pong")
                                reply.resetForRead()
                                write(reply)
                            }
                        }
                    }
                }
            }
            bound.await()
            val answer =
                recording
                    .connectTcp(Dial("server.test", 7100), ClientTls.Plaintext, config = config) {
                        val ping = BufferFactory.Default.allocate(8.bytes)
                        ping.writeText("ping")
                        ping.resetForRead()
                        write(ping)
                        var text = ""
                        read(atLeast = 4) { text = readString(4) }
                        text
                    }.fold({ it }, { error("not connected: $it") })
            assertEquals("pong", answer)
            testScheduler.runCurrent()

            val connections = recording.connections()
            val protocols = (0 until connections.size).map { connections[it].protocol }
            assertEquals(listOf(TcpWire.ACCEPTED_PROTOCOL, TcpWire.PROTOCOL).sorted(), protocols.sorted(), "both ends are listed")
            val kept = recorder.recording()
            val accepted = (0 until connections.size).map { connections[it] }.single { it.protocol == TcpWire.ACCEPTED_PROTOCOL }
            val dialled = (0 until connections.size).map { connections[it] }.single { it.protocol == TcpWire.PROTOCOL }
            val serverSteps = TcpRecordings.stepsOf(kept, accepted.session)
            val clientSteps = TcpRecordings.stepsOf(kept, dialled.session)
            assertTrue(serverSteps.any { it is TcpStep.BytesRead && it.size == 4 }, "the server's read of ping: $serverSteps")
            assertTrue(serverSteps.any { it is TcpStep.BytesWritten && it.size == 4L }, "the server's write of pong: $serverSteps")
            assertTrue(clientSteps.any { it is TcpStep.BytesRead && it.size == 4 }, "the client's read of pong: $clientSteps")
            recorder.release()
        }
}
