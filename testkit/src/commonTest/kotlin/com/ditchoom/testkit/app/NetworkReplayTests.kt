@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(
    com.ditchoom.sansio.RecordsRealBytes::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
    ExperimentalSansIoApi::class,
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
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.Connections
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FromStart
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.RecordingNetwork
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.connect
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connect
import com.ditchoom.testkit.networkMonitorScriptFromTrace
import com.ditchoom.trace.TraceEvent
import com.ditchoom.transport.network.NetworkRecordings
import com.ditchoom.transport.network.connection
import com.ditchoom.transport.network.recordedTo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

private const val ROAM_HOST = "roam.test"
private const val ROAM_PORT = 7100

/** What a network is, in a word, for a log line. */
private fun NetworkState.word(): String =
    when (this) {
        NetworkState.Offline -> "offline"
        NetworkState.Unknown -> "unknown"
        is NetworkState.Up ->
            when (val id = id) {
                is NetworkId.Link -> id.kind.toString().lowercase()
                else -> "up"
            }
    }

/**
 * The app of these tests: it asks `one` of a server and reads its answer, asks `two`, and keeps a log of what it saw and when, in the order it
 * saw it: the answers, what its network monitor told, and how its connection ended. [connect] is where its sockets come from.
 */
private class Roamer(
    private val monitor: NetworkMonitor,
    private val connect: suspend () -> Outcome<TcpConnection, Failure>,
    private val now: () -> Long,
    private val scope: CoroutineScope,
) {
    val log = ArrayList<String>()
    private val began = now()

    private fun said(what: String) {
        log += "t=${now() - began} $what"
    }

    /** One connection: asks [first], waits [pause], asks [second] on the same connection, and reads until both are answered or it ends. */
    suspend fun run(
        first: String,
        pause: Long,
        second: String,
    ) {
        val watching = scope.launch { monitor.state.collect { said("network ${it.word()}") } }
        val socket = connect().fold({ it }, { error("not connected: $it") })
        val done = CompletableDeferred<Unit>()
        var answers = 0
        val _ = socket.write { writeText(first) }
        val reading =
            scope.launch {
                val end =
                    socket.readEach {
                        said("answer ${readString()}")
                        answers++
                        if (answers == 1) {
                            scope.launch {
                                delay(pause)
                                val _ = socket.write { writeText(second) }
                            }
                        } else {
                            done.complete(Unit)
                        }
                    }
                said("connection ended ${end::class.simpleName}")
                done.complete(Unit)
            }
        done.await()
        socket.close()
        reading.cancel()
        watching.cancel()
    }
}

/** Records the roamer; [moves] is what happens to the network meanwhile. Returns its log and the file. */
private suspend fun TestScope.recordRoamer(
    moves: suspend CoroutineScope.(FakeNetwork) -> Unit,
    pause: Long = 150,
): Pair<List<String>, PlatformBuffer> {
    val net = FakeNetwork(this)
    net.host(ROAM_HOST) {
        launch {
            val _ =
                net.bindTcp(BindTo.anyAddress(Port(ROAM_PORT)), ServerTls.Plaintext, config = net.config()) {
                    serve {
                        readEach {
                            val heard = readString()
                            val _ = write { writeText("ack:$heard") }
                        }
                    }
                }
        }
    }
    val recorder = Recorder<FromStart>(4.MiB, WhenFull.Stop)
    val recording = RecordingNetwork.over(net, recorder)
    val replaying = Replaying.of(recorder, net.config().clocks.monotonic, BufferFactory.managed())
    val monitor = net.monitor.recordedTo(replaying, backgroundScope)
    testScheduler.runCurrent()
    val moving = launch { moves(net) }
    val roamer =
        Roamer(monitor, {
            recording.connect(Dial(ROAM_HOST, ROAM_PORT), ClientTls.Plaintext, config = net.config())
        }, { testScheduler.currentTime }, backgroundScope)
    roamer.run("one", pause, "two")
    moving.join()
    // What the monitor's recorder was told at the last moment is kept before the file is written.
    testScheduler.runCurrent()
    val connections = recording.connections()
    val listed = (0 until connections.size).map { connections[it] } + NetworkRecordings.connection()
    val file =
        recorder.recording().encode(
            BufferFactory.managed(),
            Connections.of(listed),
            Began.At(1_700_000_000_000),
            RealBytesOnCi.Allow,
        )
    recorder.release()
    return roamer.log to file
}

class NetworkReplayTests {
    @Test
    fun aRecordedWifiToCellularMovePlaysInOrderWithTheCalls() =
        runTest {
            val (recorded, file) =
                recordRoamer({ net ->
                    delay(100.milliseconds)
                    net.changeNetwork(NetworkKind.Cellular)
                })
            // The app saw: its first answer, the network moving at 100 ms, the connection it was on being lost at the same moment.
            assertEquals(
                listOf("t=0 network wifi", "t=0 answer ack:one", "t=100 network cellular", "t=100 connection ended Lost"),
                recorded,
            )
            val log = ArrayList<String>()
            replayApp(
                recordingOf(file),
                TcpPeer.Default.withOrigin(ROAM_HOST, ROAM_PORT),
                NetworkPeer.Default,
                realBytes = RealBytes.Allow,
            ) {
                val roamer =
                    Roamer(
                        net.monitor,
                        { net.connect(Dial(ROAM_HOST, ROAM_PORT), ClientTls.Plaintext, config = config) },
                        { currentTime },
                        backgroundScope,
                    )
                roamer.run("one", 150, "two")
                log += roamer.log
            }
            assertEquals(recorded, log)
            file.freeNativeMemory()
        }

    @Test
    fun aRecordedNetworkHintClosesNothingByItself() =
        runTest {
            val (recorded, file) =
                recordRoamer({ net ->
                    delay(100.milliseconds)
                    net.announce(NetworkState.Offline)
                })
            // The monitor said offline at 100 ms and the app's second question, at 150 ms, was answered on the same connection.
            assertEquals(listOf("t=0 network wifi", "t=0 answer ack:one", "t=100 network offline", "t=150 answer ack:two"), recorded)
            val log = ArrayList<String>()
            replayApp(
                recordingOf(file),
                TcpPeer.Default.withOrigin(ROAM_HOST, ROAM_PORT),
                NetworkPeer.Default,
                realBytes = RealBytes.Allow,
            ) {
                val roamer =
                    Roamer(
                        net.monitor,
                        { net.connect(Dial(ROAM_HOST, ROAM_PORT), ClientTls.Plaintext, config = config) },
                        { currentTime },
                        backgroundScope,
                    )
                roamer.run("one", 150, "two")
                log += roamer.log
            }
            assertEquals(recorded, log)
            file.freeNativeMemory()
        }

    @Test
    fun theRecordedStatesAreTheSameScriptAsTheTraceFileOfADeviceWouldGive() =
        runTest {
            val (_, file) =
                recordRoamer({ net ->
                    delay(100.milliseconds)
                    net.changeNetwork(NetworkKind.Cellular)
                })
            val read =
                com.ditchoom.sansio.RecordingFile
                    .read(file, BufferFactory.managed()) as com.ditchoom.sansio.ReadBack.Replayable
            val events = NetworkRecordings.eventsOf(read.recorder.recording())
            val script = networkMonitorScriptFromTrace(events)
            assertEquals(
                NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, 1), com.ditchoom.network.InternetAccess.Unobserved),
                script.initialState,
            )
            assertEquals(
                listOf(
                    NetworkState.Routable(NetworkId.Link(NetworkKind.Cellular, 2), com.ditchoom.network.InternetAccess.Unobserved),
                ),
                script.transitions.map {
                    it.state
                },
            )
            assertEquals(100.milliseconds, script.transitions.single().at)
            read.release()
            file.freeNativeMemory()
        }

    @Test
    fun oldTraceFilesAreStillReadByTheTools() {
        // Lines of a device trace from before recordings held network states (the first is verbatim from a walk capture).
        val old =
            listOf(
                "v1 1576440738708 NET Routable Link:Cellular:12 Unobserved",
                "v1 1576440838708 NET Routable Link:Wifi:3 Unobserved",
                "v1 1576440938708 NET Offline",
            )
        val script = networkMonitorScriptFromTrace(TraceEvent.parseAll(old))
        assertEquals(
            NetworkState.Routable(NetworkId.Link(NetworkKind.Cellular, 12), com.ditchoom.network.InternetAccess.Unobserved),
            script.initialState,
        )
        assertEquals(
            listOf(
                NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, 3), com.ditchoom.network.InternetAccess.Unobserved),
                NetworkState.Offline,
            ),
            script.transitions.map { it.state },
        )
        // And a line of the recording's own text is the same line: one grammar for the two.
        assertEquals(old[0], TraceEvent.parse(old[0]).toString())
    }
}
