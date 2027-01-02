@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.sansio.RecordsRealBytes::class, com.ditchoom.transport.InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.testkit.app

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Began
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.encode
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.RecordingNetwork
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.connect
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** The host and port the ticker of these tests listens on, and the address a recording of it names. */
const val TICKER_HOST = "ticker.test"
const val TICKER_PORT = 7000
const val TICKER_ADDRESS = "ticker.test:7000"

/** One frame the ticker server pushes, [wait] after the one before. */
class Push(
    val text: String,
    val wait: Duration = 100.milliseconds,
)

/** The frames a ticker told its app, and when each came (virtual milliseconds since the app subscribed). */
class Ticks(
    val frames: List<String>,
    val arrivedAt: List<Long>,
) {
    override fun equals(other: Any?): Boolean = other is Ticks && other.frames == frames && other.arrivedAt == arrivedAt

    override fun hashCode(): Int = frames.hashCode() * 31 + arrivedAt.hashCode()

    override fun toString(): String = "Ticks($frames at $arrivedAt)"
}

/**
 * The app of these tests: it sends `SUB\n` and reads length-prefixed frames (four ASCII digits, then that many characters) until the
 * server finishes. [connect] is where its sockets come from: the replay gives it the test's network.
 */
class Ticker(
    private val connect: suspend (Dial) -> Outcome<TcpConnection, Failure>,
    private val currentTime: () -> Long,
) {
    /** The correct parser: bytes are gathered across reads until a frame is whole. */
    suspend fun run(subscribeAfter: Duration = Duration.ZERO): Ticks = run(Parsing.Gathering, subscribeAfter)

    /** The parser with the classic TCP bug: it believes every read starts at a frame and holds all of it. */
    suspend fun runBuggy(): Ticks = run(Parsing.OnePerRead, Duration.ZERO)

    private enum class Parsing { Gathering, OnePerRead }

    private suspend fun run(
        parsing: Parsing,
        subscribeAfter: Duration,
    ): Ticks {
        val socket = connect(Dial(TICKER_HOST, TICKER_PORT)).fold({ it }, { error("not connected: $it") })
        // Whatever the parser does, the connection ends with the call: its staging memory goes back (linear memory is never collected).
        try {
            delay(subscribeAfter)
            val began = currentTime()
            val frames = ArrayList<String>()
            val times = ArrayList<Long>()
            val buffered = StringBuilder()
            val _ = socket.write { writeText("SUB\n") }
            val end =
                socket.readEach {
                    val got = readString()
                    when (parsing) {
                        Parsing.Gathering -> {
                            buffered.append(got)
                            while (buffered.length >= 4 && buffered.length >= 4 + buffered.substring(0, 4).toInt()) {
                                val size = buffered.substring(0, 4).toInt()
                                frames += buffered.substring(4, 4 + size)
                                times += currentTime() - began
                                buffered.deleteRange(0, 4 + size)
                            }
                        }
                        Parsing.OnePerRead -> {
                            val size = got.substring(0, 4).toInt()
                            frames += got.substring(4, 4 + size)
                            times += currentTime() - began
                        }
                    }
                }
            check(end === com.ditchoom.outcome.End.PeerFinished) { "the stream ended with $end" }
            return Ticks(frames, times)
        } finally {
            socket.abort()
        }
    }
}

/** A frame of the ticker's protocol. */
fun frame(text: String): String = text.length.toString().padStart(4, '0') + text

/** The frames the recording of the tests holds; each is its own write of the server. */
val TickerPushes: List<Push> =
    listOf(
        Push("alpha"),
        Push("bravo-bravo", 40.milliseconds),
        Push("charlie", 250.milliseconds),
        Push("delta-delta-delta", 10.milliseconds),
    )

/**
 * Records the ticker app: [app] runs on a [FakeNetwork] whose server pushes [pushes] one frame per write, with every connection of the
 * app recorded by a [RecordingNetwork]; the file names the address the app dialled.
 */
suspend fun TestScope.recordTicker(
    pushes: List<Push> = TickerPushes,
    app: suspend (Ticker) -> Unit = { it.run() },
): PlatformBuffer {
    val net = FakeNetwork(this)
    net.host(TICKER_HOST) {
        launch {
            val _ =
                net.bindTcp(BindTo.anyAddress(Port(TICKER_PORT)), ServerTls.Plaintext, config = net.config()) {
                    serve {
                        // The subscription first, then the frames, each after its wait; then our end, and we read the app's.
                        var heard = ""
                        while (!heard.endsWith("\n")) {
                            var got = ""
                            val _ = read { got = readString() }
                            heard += got
                        }
                        for (push in pushes) {
                            delay(push.wait)
                            val _ = write { writeText(frame(push.text)) }
                        }
                        val _ = closeWrite()
                        readEach { skip() }
                    }
                }
        }
    }
    val recorder = Recorder<com.ditchoom.sansio.FromStart>(4.MiB, WhenFull.Stop)
    val recording = RecordingNetwork.over(net, recorder)
    app(Ticker({ dial -> recording.connect(dial, ClientTls.Plaintext, config = net.config()) }, { currentTime() }))
    val file =
        recorder.recording().encode(
            BufferFactory.managed(),
            recording.connections(),
            Began.At(1_700_000_000_000),
            RealBytesOnCi.Allow,
        )
    recorder.release()
    return file
}

private fun TestScope.currentTime(): Long = testScheduler.currentTime
