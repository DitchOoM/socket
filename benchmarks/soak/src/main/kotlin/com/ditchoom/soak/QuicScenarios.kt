package com.ditchoom.soak

import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseChoice
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.connect
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ThreadLocalRandom
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** `-Dsoak.split=true`: a QUIC stream is read through its receive half and written through its send half. */
val SPLIT = System.getProperty("soak.split") == "true"

private val CONNECT_DEADLINE = 10.seconds
private val CONNECT_SLACK = 30.seconds

class QuicSide(
    val kind: String,
    private val port: Int,
    mem: Memory,
) {
    private val cfg: TransportConfig = mem.config(TransportConfig.Default.withConnectTimeout(10.seconds))

    /**
     * Connects and runs [block] on the connection; false when there was no connection. The connection closes gracefully after.
     *
     * A scenario's connection lives for its block, so connect and block together get one deadline. A [held] connection is kept for the
     * whole run on purpose (the long-lived ones and the heartbeats), so the block has no deadline of its own, and what is judged is what the
     * deadline is for: the time to get connected.
     */
    suspend fun connected(
        held: Boolean = false,
        block: suspend QuicConnection.() -> Unit,
    ): Boolean {
        var ok = false
        Stats.add("cli.$kind.dials")
        val t0 = System.nanoTime()

        fun judgeConnectTime() {
            val took = (System.nanoTime() - t0) / 1_000_000
            if (took > CONNECT_DEADLINE.inWholeMilliseconds + CONNECT_SLACK.inWholeMilliseconds) {
                Failures.record("DEADLINE", "$kind connect took $took ms, its deadline was ${CONNECT_DEADLINE.inWholeMilliseconds} ms")
            }
        }

        suspend fun run() {
            QuicConnection
                .connect(Quiche, "127.0.0.1", port, ALPN, quicOptions(), cfg) {
                    ok = true
                    if (held) judgeConnectTime()
                    Stats.add("cli.$kind.connected")
                    Stats.add("cli.$kind.open")
                    try {
                        block()
                    } finally {
                        Stats.add("cli.$kind.open", -1)
                    }
                }.fold({ }, { f ->
                    if (held && !ok) judgeConnectTime()
                    Stats.add("cli.$kind.connectFailed.${why(f)}")
                    ConnectLog.add(kind, f.toString())
                })
        }
        if (held) run() else deadlined("$kind connect+block", 120.seconds, slack = 30.seconds) { run() }
        return ok
    }

    private suspend fun QuicConnection.stream(): QuicStream? {
        var s: QuicStream? = null
        openStream().fold({ s = it }, { Stats.add("cli.$kind.openFailed.${it::class.simpleName}") })
        return s
    }

    private suspend fun QuicStream.finishAndDrain(what: String): Failure {
        deadlined("$kind finish", 10.seconds) { send.finish() }
        return deadlined("$what drain", 15.seconds) { drain(receive, 15.seconds) }
    }

    /** One short stream: HELLO, frames, BYE, all echoed back whole, then FIN both ways. */
    suspend fun QuicConnection.echoStream(
        frames: Int = 1 + ThreadLocalRandom.current().nextInt(3),
        maxLen: Int = 128 * 1024,
    ) {
        val s = stream() ?: return
        val id = nextConn(kind)
        val r =
            if (SPLIT) {
                exchange(
                    s,
                    kind,
                    id,
                    Plan.ECHO,
                    flags = F_EXPECT_BYE,
                    frames = frames,
                    maxLen = maxLen,
                    sendBye = true,
                    expectEcho = true,
                    ins = s.receive,
                    outs = s.send,
                )
            } else {
                exchange(s, kind, id, Plan.ECHO, flags = F_EXPECT_BYE, frames = frames, maxLen = maxLen, sendBye = true, expectEcho = true)
            }
        if (!r.byeEchoed && !r.helloEchoed && r.echoed == 0) {
            Suspects.add(kind, "stream conn=$id never started: wrote=${why(r.wrote)} read=${why(r.readEnd)}")
            return
        }
        if (!r.byeEchoed) {
            // how each end of a stream that did not come back whole looked: the shape of the write's end and the read's, with codes
            Stats.add("cli.$kind.notWhole.wrote=${r.wrote}.read=${r.readEnd}")
            // a listener that is stopped closes its connections with NO_ERROR: whether this is that is judged against the restart list
            RestartEnds.add(
                kind,
                "ECHO",
                r.readEnd,
                "$kind stream conn=$id: did not come back whole: wrote=${why(
                    r.wrote,
                )} (${r.wrote}) read=${why(r.readEnd)} (${r.readEnd}) echoed=${r.echoed}/${r.framesSent}",
            )
            return
        }
        ByeSent.entries.add(ByeSent.Entry(kind, id, System.currentTimeMillis()))
        val end = s.finishAndDrain("$kind stream")
        if (end !is End.PeerFinished) {
            RestartEnds.add(kind, "STREAM_END", end, "$kind stream conn=$id: after a clean echo the stream ended as $end, not a FIN")
        }
        Stats.add("cli.$kind.streams")
    }

    suspend fun manyStreams() {
        val m = System.getProperty("soak.streams")?.toInt() ?: (5 + ThreadLocalRandom.current().nextInt(36))
        connected {
            val c = this
            coroutineScope { repeat(m) { launch { with(c) { echoStream() } } } }
            Stats.add("cli.$kind.manyStreams", m.toLong())
        }
    }

    /** Streams written to and never read, and a connection that ends over them. */
    suspend fun unreadAtEnd() {
        val k = 1 + ThreadLocalRandom.current().nextInt(6)
        connected {
            repeat(k) {
                val s = stream() ?: return@repeat
                exchange(
                    s,
                    kind,
                    nextConn(kind),
                    Plan.ECHO,
                    flags = F_ANY_END,
                    frames = 2,
                    maxLen = 64 * 1024,
                    sendBye = false,
                    expectEcho = false,
                )
            }
            Stats.add("cli.$kind.unreadStreams", k.toLong())
        }
    }

    suspend fun clientReset() {
        connected {
            val s = stream() ?: return@connected
            exchange(
                s,
                kind,
                nextConn(kind),
                Plan.ECHO,
                flags = F_EXPECT_RESET or F_ANY_END,
                frames = 1,
                maxLen = 32 * 1024,
                sendBye = false,
                expectEcho = false,
            )
            s.send.reset(QuicAppErrorCode(11))
            s.receive.stop(QuicAppErrorCode(11))
            Stats.add("cli.$kind.clientResets")
        }
    }

    /** The server aborts the stream while the client sends: the client's write fails, soon, and the connection lives on. */
    suspend fun serverStopsStream() {
        connected {
            val s = stream() ?: return@connected
            val r =
                exchange(
                    s,
                    kind,
                    nextConn(kind),
                    Plan.SERVER_EARLY,
                    variant = Variant.ABORT,
                    flags = F_ANY_END,
                    n = 1,
                    frames = 3000,
                    maxLen =
                        64 * 1024,
                    sendBye = false,
                    expectEcho = false,
                )
            if (r.wrote ==
                null
            ) {
                Failures.record(
                    "CLIENT_SENDING",
                    "$kind: sent ${r.framesSent} frames and no write failed after the server stopped the stream",
                )
            } else {
                Stats.add("cli.$kind.stoppedStreams.${why(r.wrote)}")
            }
            echoStream() // the connection must still work
        }
    }

    /** A server handler that throws resets only its stream. */
    suspend fun serverHandlerThrows() {
        connected {
            val s = stream() ?: return@connected
            val r =
                exchange(
                    s,
                    kind,
                    nextConn(kind),
                    Plan.SERVER_ENDS,
                    variant = Variant.THROW,
                    flags = F_ANY_END,
                    n = 2,
                    frames = 2,
                    maxLen =
                        32 * 1024,
                    sendBye = false,
                    expectEcho = true,
                    readUntilEnd = true,
                )
            Stats.add("cli.$kind.handlerThrew.${why(r.readEnd)}")
            if (r.readEnd == null) Failures.record("SERVER_END", "$kind: a handler that threw never ended its stream")
            val before = Stats.get("cli.$kind.streams")
            echoStream()
            if (Stats.get("cli.$kind.streams") ==
                before
            ) {
                Failures.record("CONN_BROKEN", "$kind: the connection did not carry a stream after a handler threw on another")
            }
        }
    }

    suspend fun immediateClose() {
        connected {
            val s = stream() ?: return@connected
            exchange(
                s,
                kind,
                nextConn(kind),
                Plan.ECHO,
                flags = F_ANY_END,
                frames = 2,
                maxLen = 32 * 1024,
                sendBye = false,
                expectEcho = false,
            )
            deadlined("$kind close immediate", 15.seconds) { close(QuicCloseChoice.Immediate()) }
            var opened = false
            deadlined("$kind open after close", 10.seconds) { openStream().fold({ opened = true }, { }) }
            if (opened) Failures.record("OPEN_AFTER_CLOSE", "$kind: a stream opened on a connection closed at once")
            Stats.add("cli.$kind.immediateCloses")
        }
    }

    suspend fun serverClosesConnection() {
        connected {
            val s = stream() ?: return@connected
            exchange(
                s,
                kind,
                nextConn(kind),
                Plan.SERVER_ENDS,
                variant = 4,
                flags = F_ANY_END,
                n = 1,
                frames = 1,
                maxLen = 32 * 1024,
                sendBye = false,
                expectEcho = true,
                readUntilEnd = true,
            )
            val ended = withTimeoutOrNull(10_000) { awaitEnd() }
            if (ended ==
                null
            ) {
                Failures.record("CONN_END", "$kind: the server closed the connection and the client never saw it end in 10 s")
            } else {
                Stats.add("cli.$kind.serverClosedConn")
            }
        }
    }

    suspend fun cancelledConnect() {
        coroutineScope {
            val job = launch { connected { } }
            delay(ThreadLocalRandom.current().nextLong(0, 40))
            deadlined("$kind cancelled connect", 10.seconds) { job.cancelAndJoin() }
        }
        Stats.add("cli.$kind.cancelledConnects")
    }

    suspend fun silentStream() {
        connected {
            val s = stream() ?: return@connected
            exchange(s, kind, nextConn(kind), Plan.SILENT, flags = F_ANY_END, frames = 0, sendBye = false, expectEcho = false)
            var failed: Failure? = null
            val t0 = System.nanoTime()
            s.receive.read(Deadline.Within(1500.milliseconds)) { skip() }.fold({ }, { failed = it })
            val took = (System.nanoTime() - t0) / 1_000_000
            if (failed !is DeadlinePassed || took < 1400 || took > 4500) {
                Failures.record("SILENT_SERVER", "$kind: a stream read with a 1500 ms deadline answered $failed after $took ms")
            }
            s.send.finish()
        }
    }

    /** Connects and says nothing: the idle timeout (8 s here) ends it, or the connection stays and is closed after 25 s. */
    suspend fun idleUntilTimeout() {
        connected {
            val t0 = System.nanoTime()
            val ended = withTimeoutOrNull(25_000) { awaitEnd() }
            val took = (System.nanoTime() - t0) / 1_000_000
            if (ended == null) Stats.add("cli.$kind.idleNeverEnded") else Stats.add("cli.$kind.idleEnded")
            Stats.add("cli.$kind.idleMs", took)
        }
    }

    val scenarios: List<Pair<Int, Pair<String, suspend () -> Unit>>> =
        listOf(
            20 to ("manyStreams" to { manyStreams() }),
            8 to ("unreadAtEnd" to { unreadAtEnd() }),
            6 to ("clientReset" to { clientReset() }),
            5 to ("serverStopsStream" to { serverStopsStream() }),
            5 to ("serverHandlerThrows" to { serverHandlerThrows() }),
            5 to ("immediateClose" to { immediateClose() }),
            4 to ("serverClosesConnection" to { serverClosesConnection() }),
            8 to ("cancelledConnect" to { cancelledConnect() }),
            3 to ("silentStream" to { silentStream() }),
            1 to ("idleUntilTimeout" to { idleUntilTimeout() }),
        )

    @Suppress("unused")
    private suspend fun noCancel(block: suspend () -> Unit) = withContext(NonCancellable) { block() }
}
