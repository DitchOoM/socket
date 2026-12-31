@file:OptIn(InternalSocketApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ServerTls
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FailureReplaysTests {
    private suspend fun TestScope.pingPong(net: FakeNetwork) {
        val config = TransportConfig.Default
        val bound = CompletableDeferred<Unit>()
        net.host("replay.test") {
            launch {
                net.bindTcp(BindTo.anyAddress(Port(9100)), ServerTls.Plaintext, config = config) {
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
        net.connectTcp(Dial("replay.test", 9100), ClientTls.Plaintext, config = config) {
            val ping = BufferFactory.Default.allocate(8.bytes)
            ping.writeText("ping")
            ping.resetForRead()
            write(ping)
            read(atLeast = 4) { readString(4) }
        }
        testScheduler.runCurrent()
    }

    /** A network made while a test is kept records both ends; the failed test's bundle names the replay file. */
    @Test
    fun aKeptTestsNetworkWritesItsReplayFileWhenTheTestFails() =
        runTest {
            val test = TestName("FailureReplaysTests", "keptProbe")
            FailureReplays.begin()
            try {
                val net = FakeNetwork(this)
                pingPong(net)
                assertEquals(1, FailureReplays.networks())
                val files = FailureReplays.save(test)
                assertEquals(1, files.size, "one network, one replay file")
                assertTrue(files[0].path.endsWith("keptProbe.network.replay.recording"), files[0].path)
                assertEquals(0, FailureReplays.networks(), "the recordings are given back once written")
            } finally {
                FailureReplays.end()
            }
        }

    /** A test that passes drops what was recorded, and writes nothing. */
    @Test
    fun aPassingTestWritesNoReplayFile() =
        runTest {
            FailureReplays.begin()
            try {
                pingPong(FakeNetwork(this))
                assertEquals(1, FailureReplays.networks())
            } finally {
                FailureReplays.end()
            }
            assertEquals(0, FailureReplays.networks())
            assertTrue(FailureReplays.save(TestName("FailureReplaysTests", "passedProbe")).isEmpty())
        }

    /** Nothing keeps the test (no runner began it): a network is not wrapped, so nothing records and nothing is held. */
    @Test
    fun aNetworkOfATestNobodyKeepsRecordsNothing() =
        runTest {
            FailureReplays.end()
            pingPong(FakeNetwork(this))
            assertEquals(0, FailureReplays.networks())
        }

    /** The recording is invisible to the test: a kept test's network hands back the same types as an unkept one's, dialled and accepted. */
    @Test
    fun aKeptTestsNetworkHandsBackTheSameTypesAsAnUnkeptOne() =
        runTest {
            suspend fun typesOn(net: FakeNetwork): List<String?> {
                val config = TransportConfig.Default
                val seen = ArrayList<String?>()
                val bound = CompletableDeferred<Unit>()
                val accepted = CompletableDeferred<String?>()
                net.host("types.test") {
                    launch {
                        net.bindTcp(BindTo.anyAddress(Port(9101)), ServerTls.Plaintext, config = config) {
                            bound.complete(Unit)
                            serve {
                                accepted.complete(this::class.simpleName)
                                readEach { }
                            }
                        }
                    }
                }
                bound.await()
                net.connectTcp(Dial("types.test", 9101), ClientTls.Plaintext, config = config) {
                    seen += this::class.simpleName
                    assertTrue(this is FakeTcpConnection, "the dialled connection is the testkit's own")
                    val one = BufferFactory.Default.allocate(1.bytes)
                    one.writeByte(1)
                    one.resetForRead()
                    write(one)
                    seen += accepted.await()
                }
                testScheduler.runCurrent()
                return seen
            }
            FailureReplays.end()
            val unkept = typesOn(FakeNetwork(this))
            FailureReplays.begin()
            try {
                val kept = typesOn(FakeNetwork(this))
                assertEquals(1, FailureReplays.networks(), "the kept network did record")
                assertEquals(unkept, kept)
            } finally {
                FailureReplays.end()
            }
        }

    /** A browser prints a file as one marker line the evidence reader decodes. */
    @Test
    fun aMarkerLineCarriesAFileAsOneLine() {
        val line = flightMarkerLine("core-flight/T/m.failure.txt", "boom\nline two".encodeToByteArray())
        assertTrue(line.startsWith(FLIGHT_MARKER_BEGIN) && line.endsWith(FLIGHT_MARKER_END))
        assertTrue('\n' !in line, "one line")
        val body = line.removePrefix(FLIGHT_MARKER_BEGIN).removeSuffix(FLIGHT_MARKER_END)
        assertEquals("core-flight/T/m.failure.txt", body.substringBefore("::"))
        assertEquals("boom\nline two", Base64.decode(body.substringAfter("::")).decodeToString())
    }
}
