@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.tcp.testkit.contract

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.Connections
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.WhenFull
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.ConnectAnswer
import com.ditchoom.tcp.ConnectionEnd
import com.ditchoom.tcp.RecordingNetwork
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TcpRecordings
import com.ditchoom.tcp.TcpStep
import com.ditchoom.tcp.TcpWire
import com.ditchoom.tcp.bind
import com.ditchoom.tcp.connect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration

/** How an engine makes a connected pair whose client end is dialled through a [RecordingNetwork]: what the recording suite is run with. */
fun interface RecordedTcpPairs {
    /** A pair whose [TcpPair.client] was opened through [network]. */
    suspend fun create(network: RecordingNetwork): TcpPair

    /**
     * The test is over: returns only once everything the factory made (connections and listeners) has CLOSED. A factory whose pairs
     * close themselves keeps this one.
     */
    suspend fun dispose() {}
}

/**
 * What a TCP engine tells a recording ([RecordingNetwork]): the proof that what was recorded is what the app was given, whatever
 * engine made the socket. An engine subclasses it once with a factory of pairs dialled through the network it is handed.
 *
 * - every byte the client's reads delivered is in the recording, in order, and nothing else is: recorded reads equal delivered reads;
 * - the client's sends are recorded by their sizes, its half close once, and its end with how the reads saw it;
 * - the dial's answer is the first thing a recording holds, and a refused dial is told as refused.
 */
abstract class TcpRecordingContract(
    private val pairs: RecordedTcpPairs,
) {
    private val memory = BufferFactory.Default

    @OptIn(RecordsRealBytes::class)
    private fun recordingNetwork(recorder: Recorder<FromStart>) = RecordingNetwork.of(recorder)

    @Test
    fun recordedReadsEqualDeliveredReads() =
        runRecorded {
            val recorder = Recorder<FromStart>(8.MiB, WhenFull.Stop)
            val net = recordingNetwork(recorder)
            val pair = pairs.create(net)
            val sent = patterned(SERVED_BYTES)
            val serving =
                async {
                    // Several writes of different sizes: the engine cuts them into reads as it pleases.
                    var from = 0
                    for (size in SIZES) {
                        val part = sent.substring(from, from + size)
                        pair.accepted.write { writeText(part) }.mustSucceed()
                        from += size
                    }
                    pair.accepted.write { writeText(sent.substring(from)) }.mustSucceed()
                    pair.accepted.closeWrite().mustSucceed()
                }
            val delivered = pair.client.readToEnd()
            serving.await()
            assertEquals(sent, delivered.text)
            // Told to the recording when the reads are closed: the app is done with the connection.
            pair.client.close(Duration.INFINITE)
            pair.accepted.close(Duration.INFINITE)
            val steps = stepsOf(recorder, net)
            assertEquals(sent, steps.filterIsInstance<TcpStep.BytesRead>().joinToString("") { it.text() })
            assertEquals(delivered.text.length, steps.filterIsInstance<TcpStep.BytesRead>().sumOf { it.size })
            recorder.release()
        }

    @Test
    fun theClientsSendsItsHalfCloseAndItsEndAreRecorded() =
        runRecorded {
            val recorder = Recorder<FromStart>(1.MiB, WhenFull.Stop)
            val net = recordingNetwork(recorder)
            val pair = pairs.create(net)
            pair.client.write { writeText("ping") }.mustSucceed()
            pair.client.write { writeText("more") }.mustSucceed()
            pair.client.closeWrite().mustSucceed()
            val asked = pair.accepted.readToEnd()
            assertEquals("pingmore", asked.text)
            pair.accepted.write { writeText("pong") }.mustSucceed()
            pair.accepted.closeWrite().mustSucceed()
            assertEquals("pong", pair.client.readToEnd().text)
            pair.client.close(Duration.INFINITE)
            pair.accepted.close(Duration.INFINITE)
            val steps = stepsOf(recorder, net)
            assertIs<TcpStep.ConnectAnswered>(steps.first())
            assertEquals(ConnectAnswer.Connected, (steps.first() as TcpStep.ConnectAnswered).answer)
            assertEquals(8L, steps.filterIsInstance<TcpStep.BytesWritten>().sumOf { it.size })
            assertEquals(1, steps.filterIsInstance<TcpStep.OurDirectionEnded>().size)
            // Our FIN was after both sends, and the end of the connection is the peer's FIN we read to.
            assertTrue(steps.indexOfFirst { it is TcpStep.OurDirectionEnded } > steps.indexOfLast { it is TcpStep.BytesWritten })
            assertEquals(ConnectionEnd.PeerFinished, steps.filterIsInstance<TcpStep.ConnectionEnded>().single().end)
            // Times never go backwards.
            assertEquals(steps.map { it.at.raw }.sorted(), steps.map { it.at.raw })
            recorder.release()
        }

    @Test
    fun aRefusedDialIsTheOnlyThingTheRecordingHolds() =
        runRecorded {
            val recorder = Recorder<FromStart>(1.MiB, WhenFull.Stop)
            val net = recordingNetwork(recorder)
            val listener =
                TcpListener.bind(BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral), ServerTls.Plaintext).orReturn {
                    fail("not bound: $it")
                }
            val port = listener.port
            listener.stopAccepting()
            net.connect(Dial(LOOPBACK, port), ClientTls.Plaintext).fold({
                it.abort()
                fail("a closed port accepted a connection")
            }, { })
            val steps = stepsOf(recorder, net)
            assertEquals(listOf(ConnectAnswer.Refused), steps.map { assertIs<TcpStep.ConnectAnswered>(it).answer })
            recorder.release()
        }

    private fun stepsOf(
        recorder: Recorder<FromStart>,
        net: RecordingNetwork,
    ): List<TcpStep> {
        val connections: Connections = net.connections()
        assertEquals(1, connections.size)
        assertEquals(TcpWire.PROTOCOL, connections[0].protocol)
        return TcpRecordings.stepsOf(recorder.recording(), connections[0].session)
    }

    private fun TcpStep.BytesRead.text(): String {
        val out = memory.allocate(size.bytes)
        writeTo(out)
        out.resetForRead()
        return out.readText(size).also { out.freeNativeMemory() }
    }

    /** [size] characters of a pattern that tells every position apart from its neighbours (ASCII, so a text is its bytes). */
    private fun patterned(size: Int): String {
        val sb = StringBuilder(size)
        for (i in 0 until size) sb.append('a' + (i * 7 + i / 26) % 26)
        return sb.toString()
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val SERVED_BYTES = 300_000
        val SIZES = listOf(1, 17, 4_000, 65_536, 100_000)
    }

    /** One test of the suite: its pairs are closed, and awaited, when it ends, however it ends (the kit takes no after-test hook of the framework). */
    private fun runRecorded(body: suspend CoroutineScope.() -> Unit) = runTcpContract(pairs::dispose, body)
}
