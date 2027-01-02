package com.ditchoom.soak

import com.ditchoom.address.Dial
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.connectTcp
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ThreadLocalRandom
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What this file's connections and servers belong to: nothing ends it, each leaves it when it ends. */
private val tcpOwner = ConnectionScope(CoroutineScope(SupervisorJob()))

/** Where connects that did not connect are written down, with the time, so a refusal can be matched to a listener restart afterwards. */
object ConnectLog {
    class Entry(
        val kind: String,
        val atMs: Long,
        val text: String,
    )

    val entries = ConcurrentLinkedQueue<Entry>()

    fun add(
        kind: String,
        text: String,
    ) {
        if (entries.size < 50_000) entries.add(Entry(kind, System.currentTimeMillis(), text))
    }
}

/**
 * Something that went wrong in a way a listener restart explains: a connection the kernel accepted for a listener that was stopped before it
 * accepted it, which then never got going. The end of the run keeps each only if a restart of that listener was not near it.
 */
object Suspects {
    class Entry(
        val kind: String,
        val atMs: Long,
        val text: String,
    )

    val entries = ConcurrentLinkedQueue<Entry>()

    fun add(
        kind: String,
        text: String,
    ) {
        Stats.add("cli.$kind.neverStarted")
        entries.add(Entry(kind, System.currentTimeMillis(), text))
    }
}

/** A graceful end that the client made: its id and when, matched at the end against the server's list of BYEs that arrived. */
object ByeSent {
    class Entry(
        val kind: String,
        val id: Long,
        val atMs: Long,
    )

    val entries = ConcurrentLinkedQueue<Entry>()
}

/**
 * Matches the client's graceful ends against the server's list of BYEs that arrived whole, a phase at a time: what is older than the cutoff
 * is judged and forgotten, so neither side's list grows with the run. The server hands over its list and empties it; an id it reported
 * that the client has not yet recorded waits for a few rounds.
 */
object ByeLedger {
    private val reported = HashMap<Long, Int>()
    private var round = 0
    var sent = 0L
    var verified = 0L
    var missingNearBounce = 0L
    var unexplained = 0L
    val unexplainedDetails = ArrayList<String>()
    var windows: List<BounceWindow> = emptyList()

    fun verify(
        ctl: Control,
        cutoffMs: Long,
    ) {
        round++
        for (l in ctl.lines("BYES")) l.toLongOrNull()?.let { reported[it] = round }
        windows = ctl.lines("BOUNCES").mapNotNull { Judging.parseWindow(it) }
        RestartEnds.judge(windows, cutoffMs)
        val it = ByeSent.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.atMs >= cutoffMs) continue
            it.remove()
            sent++
            if (reported.remove(e.id) != null) {
                verified++
            } else if (windows.any { w -> w.kind == e.kind && e.atMs in (w.startMs - 8000)..saturatingPlus(w.endMs, 8000) }) {
                missingNearBounce++
            } else {
                unexplained++
                if (unexplainedDetails.size < 20) unexplainedDetails.add("${e.kind} id=${e.id} at=${e.atMs}")
            }
        }
        reported.entries.removeIf { round - it.value > 3 }
    }
}

/** The TCP or TLS side of the churn: every way to end a connection, each against the server's plan for it. */
class TcpSide(
    val kind: String,
    private val port: Int,
    mem: Memory,
    tls: Boolean,
) {
    val cfg: TransportConfig = mem.config(TransportConfig.Default.withConnectTimeout(10.seconds))
    private val clientTls: ClientTls = if (tls) TlsConfig.Insecure else ClientTls.Plaintext
    private val options: TcpOptions = mem.tcpOptions

    suspend fun dial(): TcpConnection? {
        var got: TcpConnection? = null
        val r =
            deadlined(
                "$kind connect",
                10.seconds,
            ) { tcpOwner.connectTcp(Dial("127.0.0.1", port), clientTls, options = options, config = cfg) }
        r.fold({ got = it }, { f ->
            Stats.add("cli.$kind.connectFailed.${why(f)}")
            ConnectLog.add(kind, f.toString())
        })
        Stats.add("cli.$kind.dials")
        if (got != null) Stats.add("cli.$kind.connected")
        return got
    }

    private suspend fun TcpConnection.end(how: String = "close") {
        deadlined("$kind $how", 15.seconds) { close(Shutdown.DEFAULT_WITHIN) }
    }

    private fun maxLen() = if (ThreadLocalRandom.current().nextInt(20) == 0) MAX_LEN else 64 * 1024

    /** Graceful close from the client, with nothing unread: every frame and the BYE written before close() must reach the server. */
    suspend fun clientGraceful() {
        val c = dial() ?: return
        val id = nextConn(kind)
        val frames = 1 + ThreadLocalRandom.current().nextInt(6)
        val r =
            exchange(c, kind, id, Plan.SINK, flags = F_EXPECT_BYE, frames = frames, maxLen = maxLen(), sendBye = true, expectEcho = false)
        c.end()
        if (r.byeSent) {
            ByeSent.entries.add(ByeSent.Entry(kind, id, System.currentTimeMillis()))
            Stats.add("cli.$kind.gracefulClientEnds")
        } else {
            Stats.add("cli.$kind.gracefulClientWriteFailed.${why(r.wrote)}")
        }
    }

    /** A plain echo conversation, read to its BYE, then close() called twice in a row and twice at once. */
    suspend fun echoThenDoubleClose() {
        val c = dial() ?: return
        val id = nextConn(kind)
        val r =
            exchange(
                c,
                kind,
                id,
                Plan.ECHO,
                flags = F_EXPECT_BYE,
                frames = 1 + ThreadLocalRandom.current().nextInt(4),
                maxLen = maxLen(),
                sendBye = true,
                expectEcho = true,
            )
        if (!r.byeEchoed && !r.helloEchoed && r.echoed == 0) {
            Suspects.add(kind, "echo conn=$id never started: wrote=${why(r.wrote)} read=${why(r.readEnd)}")
        } else if (!r.byeEchoed) {
            Failures.record(
                "ECHO",
                "$kind conn=$id: the conversation did not come back whole: wrote=${why(
                    r.wrote,
                )} read=${why(r.readEnd)} echoed=${r.echoed}/${r.framesSent}",
            )
        } else {
            ByeSent.entries.add(ByeSent.Entry(kind, id, System.currentTimeMillis()))
        }
        c.end("close#1")
        c.end("close#2")
        coroutineScope {
            launch { c.end("close#3") }
            launch { c.end("close#4") }
        }
        Stats.add("cli.$kind.doubleClose")
    }

    /** The server ends it ([variant]) after n echoed frames; the client reads everything it should and the end. */
    suspend fun serverEnds(variant: Int) {
        val c = dial() ?: return
        val id = nextConn(kind)
        val n = 1 + ThreadLocalRandom.current().nextInt(5)
        val r =
            exchange(
                c,
                kind,
                id,
                Plan.SERVER_ENDS,
                variant = variant,
                flags = F_ANY_END,
                n = n.toLong(),
                frames = n,
                maxLen = maxLen(),
                sendBye = false,
                expectEcho = true,
                readUntilEnd = true,
            )
        Stats.add("cli.$kind.serverEnds.$variant.${why(r.readEnd)}")
        when {
            !r.helloEchoed &&
                r.echoed == 0 &&
                Judging.isAbortBeforeFirstEcho(
                    variant,
                    r.readEnd,
                ) -> Expected.add("AbortBeforeFirstEcho.$kind")
            !r.helloEchoed && r.echoed == 0 ->
                Suspects.add(
                    kind,
                    "serverEnds($variant) conn=$id never started: wrote=${why(r.wrote)} read=${why(r.readEnd)}",
                )
            variant == Variant.CLOSE || variant == Variant.DOUBLE_CLOSE ->
                if (!r.byeEchoed || r.readEnd !is End.PeerFinished) {
                    Failures.record(
                        "SERVER_CLOSE",
                        "$kind conn=$id: a graceful close by the server lost something: bye=${r.byeEchoed} end=${r.readEnd} echoed=${r.echoed}/$n wrote=${r.wrote}",
                    )
                }
            else ->
                if (r.readEnd ==
                    null
                ) {
                    Failures.record("SERVER_END", "$kind conn=$id: server variant $variant never ended the link: wrote=${r.wrote}")
                }
        }
        c.end()
    }

    /** The server pushes frames; the client reads a few and ends it its own way, with the server still sending. */
    suspend fun clientEndsWhilePushing(how: String) {
        val c = dial() ?: return
        val id = nextConn(kind)
        val hello = buildFrame(T_HELLO, id, 0, 0, helloExtra(Plan.PUSH, flags = F_ANY_END))
        c.write(hello, Deadline.Within(10.seconds))
        hello.freeIfNeeded()
        var next = 1L
        val v =
            FrameVerifier(
                "client $kind push conn=$id",
                onHeader = { h ->
                    if (h.type != T_DATA ||
                        h.seq != next ||
                        h.conn != id
                    ) {
                        "pushed frame type=${h.type} seq=${h.seq}, expected DATA seq=$next"
                    } else {
                        null
                    }
                },
                onFrame = { next++ },
            )
        val want = 1 + ThreadLocalRandom.current().nextInt(4)
        while (next <= want) {
            var failed: Failure? = null
            deadlined(
                "$kind push read",
                20.seconds,
            ) { c.read(Deadline.Within(20.seconds)) { v.feed(unguarded()) } }.fold({ }, { failed = it })
            if (failed != null) {
                if (next ==
                    1L
                ) {
                    Suspects.add(kind, "push conn=$id never started: $failed")
                } else {
                    Failures.record("PUSH", "$kind conn=$id: the pushed stream ended after ${next - 1} frames: $failed")
                }
                break
            }
            if (v.broken) break
        }
        when (how) {
            "abort" -> {
                c.abort()
                c.end("close after abort")
            }
            "double" -> {
                c.end("close#1")
                c.end("close#2")
            }
            else -> c.end()
        }
        Stats.add("cli.$kind.pushEnds.$how")
    }

    /** The server closes after n frames while the client is still sending: the client's write must fail, not wait. */
    suspend fun serverEndsWhileClientSends(variant: Int) {
        val c = dial() ?: return
        val id = nextConn(kind)
        val r =
            exchange(
                c,
                kind,
                id,
                Plan.SERVER_EARLY,
                variant = variant,
                flags = F_ANY_END,
                n = 2,
                frames = 600,
                maxLen = 64 * 1024,
                sendBye = false,
                expectEcho = false,
            )
        if (r.wrote == null) {
            // A server that closes gracefully keeps draining what the client still sends until its own limit; only an abort must fail the writer.
            if (variant ==
                Variant.ABORT
            ) {
                Failures.record(
                    "CLIENT_SENDING",
                    "$kind conn=$id: sent ${r.framesSent} frames and no write failed after the server aborted it",
                )
            } else {
                Stats.add("cli.$kind.sendingToClosedServerNeverFailed")
            }
        } else {
            Stats.add("cli.$kind.sendingEnds.$variant.${why(r.wrote)}")
        }
        c.end()
    }

    /** The client resets the connection after writing some frames; close() afterwards is harmless. */
    suspend fun abortAfterWriting() {
        val c = dial() ?: return
        val id = nextConn(kind)
        exchange(
            c,
            kind,
            id,
            Plan.SINK,
            flags = F_ANY_END or F_EXPECT_RESET,
            frames = 1 + ThreadLocalRandom.current().nextInt(3),
            maxLen = maxLen(),
            sendBye = false,
            expectEcho = false,
        )
        c.abort()
        c.abort()
        c.end("close after abort")
        Stats.add("cli.$kind.aborts")
    }

    /** A connect cancelled at a random moment: nothing may stay open, and nothing may hang. */
    suspend fun cancelledConnect() {
        coroutineScope {
            val job =
                launch {
                    val c = dial()
                    if (c != null) withContext(NonCancellable) { c.close(Shutdown.DEFAULT_WITHIN) }
                }
            delay(ThreadLocalRandom.current().nextLong(0, 30))
            deadlined("$kind cancelled connect", 10.seconds) { job.cancelAndJoin() }
        }
        Stats.add("cli.$kind.cancelledConnects")
    }

    /** A read cancelled while parked: the cancel returns at once and the connection can still be closed. */
    suspend fun cancelledRead() {
        val c = dial() ?: return
        val id = nextConn(kind)
        val hello = buildFrame(T_HELLO, id, 0, 0, helloExtra(Plan.ECHO, flags = F_ANY_END))
        c.write(hello, Deadline.Within(10.seconds))
        hello.freeIfNeeded()
        var firstFailed: Failure? = null
        c.read(Deadline.Within(10.seconds)) { skip() }.fold({ }, { firstFailed = it }) // the HELLO's echo
        if (firstFailed != null) {
            Suspects.add(kind, "cancelledRead conn=$id never started: $firstFailed")
            c.end()
            return
        }
        val t0 = System.nanoTime()
        val r = withTimeoutOrNull(150) { c.read(Deadline.UntilClosed) { skip() } }
        val took = (System.nanoTime() - t0) / 1_000_000
        if (r != null) Failures.record("CANCEL_READ", "$kind: a read with nothing to read returned $r")
        if (took > 150 + 3000) Failures.record("CANCEL_READ", "$kind: a cancelled read took $took ms to return")
        c.end()
        Stats.add("cli.$kind.cancelledReads")
    }

    /** A write cancelled while the peer reads nothing: the cancel returns, and the connection closes. */
    suspend fun cancelledWrite() {
        val c = dial() ?: return
        val id = nextConn(kind)
        val hello = buildFrame(T_HELLO, id, 0, 0, helloExtra(Plan.NO_READ, flags = F_ANY_END))
        c.write(hello, Deadline.Within(10.seconds))
        hello.freeIfNeeded()
        var cancelled = false
        var i = 0
        while (!cancelled && i++ < 400) {
            val f = buildFrame(T_DATA, id, i.toLong(), MAX_LEN, 0)
            val t0 = System.nanoTime()
            val r = withTimeoutOrNull(400) { c.write(f, Deadline.Within(30.seconds)) }
            val took = (System.nanoTime() - t0) / 1_000_000
            f.freeIfNeeded()
            if (r == null) {
                cancelled = true
                if (took > 400 + 3000) Failures.record("CANCEL_WRITE", "$kind: a cancelled write took $took ms to return")
            } else {
                var failed: Failure? = null
                r.fold({ }, { failed = it })
                if (failed != null) {
                    Stats.add("cli.$kind.cancelWrite.endedFirst.${why(failed)}")
                    break
                }
            }
        }
        Stats.add(if (cancelled) "cli.$kind.cancelledWrites" else "cli.$kind.cancelledWritesNotBlocked")
        c.end()
    }

    /** The server's own read deadline passes because this client says nothing; the server then closes and the client reads the end. */
    suspend fun silentClient() {
        val c = dial() ?: return
        val id = nextConn(kind)
        val hello = buildFrame(T_HELLO, id, 0, 0, helloExtra(Plan.SERVER_TIMEOUT, flags = F_ANY_END))
        c.write(hello, Deadline.Within(10.seconds))
        hello.freeIfNeeded()
        var failed: Failure? = null
        val t0 = System.nanoTime()
        c.read(Deadline.Within(8.seconds)) { skip() }.fold({ }, { failed = it })
        val took = (System.nanoTime() - t0) / 1_000_000
        if (failed !is End.PeerFinished) {
            // a reset inside a restart of this listener is that restart's own effect: judged against the restart list, as QUIC ends are
            RestartEnds.add(
                kind,
                "SILENT_CLIENT",
                failed,
                "$kind: after the server's timeout the client read $failed after $took ms, not the server's close",
            )
        }
        c.end()
    }

    /** The server never answers: this client's read deadline must pass on time, and the link is still usable after. */
    suspend fun silentServer() {
        val c = dial() ?: return
        val id = nextConn(kind)
        val hello = buildFrame(T_HELLO, id, 0, 0, helloExtra(Plan.SILENT, flags = F_ANY_END))
        c.write(hello, Deadline.Within(10.seconds))
        hello.freeIfNeeded()
        var failed: Failure? = null
        val t0 = System.nanoTime()
        c.read(Deadline.Within(1500.milliseconds)) { skip() }.fold({ }, { failed = it })
        val took = (System.nanoTime() - t0) / 1_000_000
        if (failed !is DeadlinePassed || took < 1400 || took > 4500) {
            // only a reset can be a restart's effect: a late or early deadline never is
            RestartEnds.add(kind, "SILENT_SERVER", failed, "$kind: a read with a 1500 ms deadline answered $failed after $took ms")
        }
        c.end()
        Stats.add("cli.$kind.silentServers")
    }

    suspend fun emptyClose() {
        val c = dial() ?: return
        c.end()
    }

    /** HELLO whole, then ten bytes of the next header, then close. */
    suspend fun truncated() {
        val c = dial() ?: return
        val id = nextConn(kind)
        val hello = buildFrame(T_HELLO, id, 0, 0, helloExtra(Plan.SINK, flags = F_ANY_END))
        val part = buildFrame(T_DATA, id, 1, 100, 0)
        part.setLimit(10)
        c.write(hello, Deadline.Within(10.seconds))
        c.write(part, Deadline.Within(10.seconds))
        hello.freeIfNeeded()
        part.freeIfNeeded()
        c.end()
    }

    val scenarios: List<Pair<Int, Pair<String, suspend () -> Unit>>> =
        listOf(
            20 to ("clientGraceful" to { clientGraceful() }),
            8 to ("echoDoubleClose" to { echoThenDoubleClose() }),
            8 to ("serverClose" to { serverEnds(Variant.CLOSE) }),
            4 to ("serverDoubleClose" to { serverEnds(Variant.DOUBLE_CLOSE) }),
            4 to ("serverAbort" to { serverEnds(Variant.ABORT) }),
            4 to ("serverThrows" to { serverEnds(Variant.THROW) }),
            5 to ("pushClientClose" to { clientEndsWhilePushing("close") }),
            3 to ("pushClientAbort" to { clientEndsWhilePushing("abort") }),
            3 to ("pushClientDouble" to { clientEndsWhilePushing("double") }),
            3 to ("serverClosesWhileSending" to { serverEndsWhileClientSends(Variant.CLOSE) }),
            3 to ("serverAbortsWhileSending" to { serverEndsWhileClientSends(Variant.ABORT) }),
            6 to ("clientAbort" to { abortAfterWriting() }),
            6 to ("cancelledConnect" to { cancelledConnect() }),
            4 to ("cancelledRead" to { cancelledRead() }),
            2 to ("cancelledWrite" to { cancelledWrite() }),
            2 to ("silentClient" to { silentClient() }),
            2 to ("silentServer" to { silentServer() }),
            3 to ("emptyClose" to { emptyClose() }),
            2 to ("truncated" to { truncated() }),
        )
}
