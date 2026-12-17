package com.ditchoom.soak

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import kotlinx.coroutines.yield
import java.util.concurrent.ThreadLocalRandom
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** `-Dsoak.echoCopy=true`: the server copies what it was lent into a buffer of its own before echoing it (to tell a lent buffer's write from the stream). */
val ECHO_COPY = System.getProperty("soak.echoCopy") == "true"

private fun buildCopy(b: com.ditchoom.buffer.ReadBuffer): com.ditchoom.buffer.PlatformBuffer {
    val own = BufferFactory.Default.allocate(b.remaining().bytes)
    own.write(b)
    own.resetForRead()
    return own
}

/** How a link ends from this side, whatever the transport. */
interface Ender {
    suspend fun close()

    fun abort()

    /** A QUIC connection is closed at once; a TCP connection has no such thing and aborts. */
    suspend fun closeConnectionNow() = abort()
}

/** A message size, 1 byte to 1 MiB, uniform in the exponent: most are small, a few are a megabyte. */
fun randomSize(): Int {
    val bits = ThreadLocalRandom.current().nextInt(0, 21)
    return minOf(MAX_LEN, 1 + ThreadLocalRandom.current().nextInt(1 shl bits))
}

private class SrvState(
    val kind: String,
) {
    var helloSeen = false
    var plan = 0
    var variant = 0
    var flags = 0
    var n = 0L
    var conn = 0L
    var dataFrames = 0L
    var dataBytes = 0L
    var nextSeq = 1L // HELLO is seq 0
    var byeSeen = false
    var echo = false
    var endNow = false
    var echoFailed: Failure? = null

    /**
     * What came before the HELLO was whole, which says whether to echo: a chunk the transport cut inside the HELLO is
     * judged only once the rest arrives, and is echoed with it, so the echo is the stream whole from its first byte.
     */
    var beforeHello = ByteArray(0)
}

/**
 * The server's side of one link, TCP, TLS or one QUIC stream, as the HELLO's plan says. Everything it sees is checked: header,
 * order, payload bytes, and at a graceful end that a BYE came whole. What the library does with it is the point; what this does is
 * only judge.
 */
suspend fun <L> serveLink(
    link: L,
    kind: String,
    ender: Ender,
) where L : ByteIn, L : ByteOut {
    Stats.add("srv.$kind.links")
    Stats.add("srv.active")
    val t0 = System.nanoTime()
    val st = SrvState(kind)
    var specialDone = false
    val v =
        FrameVerifier(
            "server $kind",
            onHeader = { h ->
                when {
                    !st.helloSeen -> {
                        if (h.type != T_HELLO) {
                            "first frame is not a HELLO"
                        } else {
                            st.helloSeen = true
                            st.plan = h.plan
                            st.variant = h.variant
                            st.flags = h.flags
                            st.n = h.n
                            st.conn = h.conn
                            st.echo = st.plan == Plan.ECHO || st.plan == Plan.SERVER_ENDS
                            null
                        }
                    }
                    h.type == T_HELLO -> "second HELLO"
                    h.conn != st.conn -> "frame of conn ${h.conn}, expected ${st.conn}"
                    h.type == T_DATA && h.seq != st.nextSeq -> "DATA seq ${h.seq}, expected ${st.nextSeq}"
                    h.type == T_BYE && (h.seq != st.dataBytes || h.extra != st.dataFrames) ->
                        "BYE says ${h.extra} frames and ${h.seq} bytes, ${st.dataFrames} and ${st.dataBytes} arrived"
                    else -> {
                        if (h.type == T_DATA) st.nextSeq++
                        null
                    }
                }
            },
            onFrame = { h ->
                when (h.type) {
                    T_DATA -> {
                        if ((st.flags and F_HEARTBEAT) != 0) Watchtower.pingSeen(st.conn)
                        st.dataFrames++
                        st.dataBytes += h.len
                        Stats.add("srv.$kind.frames")
                        Stats.add("srv.$kind.bytes", h.len.toLong())
                        if ((st.plan == Plan.SERVER_ENDS || st.plan == Plan.SERVER_EARLY) && st.dataFrames == st.n) st.endNow = true
                    }
                    T_BYE -> {
                        st.byeSeen = true
                        ByeLog.ids.add(st.conn)
                        Stats.add("srv.$kind.bye")
                    }
                }
            },
        )
    var ended: Failure? = null
    try {
        while (true) {
            val limit =
                when {
                    !st.helloSeen -> 15.seconds
                    st.plan == Plan.ECHO || st.plan == Plan.SINK -> 120.seconds
                    else -> 30.seconds
                }
            val r =
                deadlined("server $kind read", limit) {
                    link.read(Deadline.Within(limit)) {
                        val b = unguarded()
                        val start = b.position()
                        val earlier = st.beforeHello
                        if (!st.helloSeen) st.beforeHello = earlier + ByteArray(b.remaining()) { b.get(start + it) }
                        v.feed(b)
                        val end = b.position()
                        if (st.echo && !v.broken && end > start) {
                            if (earlier.isNotEmpty()) {
                                val first = BufferFactory.Default.allocate(earlier.size.bytes)
                                for (x in earlier) first.writeByte(x)
                                first.resetForRead()
                                link.write(first, Deadline.Within(30.seconds)).fold({ }, { st.echoFailed = it })
                                first.freeIfNeeded()
                            }
                            st.beforeHello = ByteArray(0)
                            b.position(start)
                            if (ECHO_COPY) {
                                val own = buildCopy(b)
                                link.write(own, Deadline.Within(30.seconds)).fold({ }, { st.echoFailed = it })
                                own.freeIfNeeded()
                            } else {
                                link.write(b, Deadline.Within(30.seconds)).fold({ }, { st.echoFailed = it })
                            }
                            b.position(end)
                        }
                    }
                }
            var failed: Failure? = null
            r.fold({ }, { failed = it })
            if (failed != null) {
                ended = failed
                break
            }
            if (st.echoFailed != null) {
                ended = st.echoFailed
                Stats.add("srv.$kind.echoWriteFailed")
                break
            }
            if (v.broken) {
                ender.abort()
                return
            }
            if (st.endNow) {
                serverEnd(link, st, ender)
                return
            }
            if (st.helloSeen && !specialDone) {
                when (st.plan) {
                    Plan.PUSH -> {
                        specialDone = true
                        push(link, st, kind)
                        return
                    }
                    Plan.SILENT -> {
                        specialDone = true
                        // keep reading to the end, discarding
                    }
                    Plan.NO_READ -> {
                        kotlinx.coroutines.delay(3000)
                        ender.close()
                        return
                    }
                    Plan.SERVER_TIMEOUT -> {
                        val t = System.nanoTime()
                        val timed = link.read(Deadline.Within(1500.milliseconds)) { skip() }
                        val took = (System.nanoTime() - t) / 1_000_000
                        var why: Failure? = null
                        timed.fold({ }, { why = it })
                        if (why !is DeadlinePassed) {
                            Failures.record(
                                "TIMEOUT",
                                "server $kind: a silent peer's read answered $why after $took ms, not a passed deadline",
                            )
                        } else if (took < 1400 || took > 4000) {
                            Failures.record("TIMEOUT", "server $kind: read deadline 1500 ms passed after $took ms")
                        } else {
                            Stats.add("srv.$kind.timeoutOk")
                        }
                        ender.close()
                        return
                    }
                }
            }
        }
        val end = ended
        Stats.add("srv.$kind.end.${end?.let { it::class.simpleName }}")
        if (end is End.PeerFinished) {
            if ((st.flags and F_EXPECT_BYE) != 0 && !st.byeSeen && st.helloSeen) {
                Failures.record(
                    "LOST_TAIL",
                    "server $kind: peer finished without a BYE after ${st.dataFrames} frames, ${st.dataBytes} bytes (conn ${st.conn})",
                )
            }
            if (v.inFrame && (st.flags and F_ANY_END) == 0) {
                Failures.record("TRUNCATED", "server $kind: peer finished inside a frame (conn ${st.conn}, plan ${st.plan})")
            }
        } else if (end is End.PeerReset || end is End.PeerClosed || end is End.Lost) {
            if (st.helloSeen && (st.flags and (F_EXPECT_RESET or F_ANY_END)) == 0 && (st.plan == Plan.ECHO || st.plan == Plan.SINK)) {
                Failures.record(
                    "RESET",
                    "server $kind: unexpected end $end after ${st.dataFrames} frames (conn ${st.conn}, flags ${st.flags})",
                )
            }
        } else if (end is DeadlinePassed) {
            if (st.plan == Plan.ECHO || st.plan == Plan.SINK || !st.helloSeen) {
                // The client's reset can be lost by the system (macOS, see Judging.clientResetLostBySystem), only for a link whose client announced
                // that reset; the kernel is asked only now, once per such idle link.
                val orphans =
                    if (Judging.IS_MAC &&
                        st.plan == Plan.SINK &&
                        (st.flags and F_EXPECT_RESET) != 0
                    ) {
                        KernelView.serverOrphans(kind)
                    } else {
                        emptyList()
                    }
                if (orphans != null && Judging.clientResetLostBySystem(Judging.IS_MAC, st.plan, st.flags, orphans)) {
                    Expected.add("ResetLostBySystem.client.$kind")
                } else if (orphans == null) {
                    Failures.record(
                        "KERNEL_LIST_UNREADABLE",
                        "server $kind: no byte for the read deadline, plan ${st.plan}, kernel list unreadable",
                    )
                } else {
                    Failures.record("IDLE", "server $kind: no byte for the read deadline, plan ${st.plan} hello=${st.helloSeen}")
                }
            }
        }
        if (end is End.PeerFinished) ender.close()
    } catch (e: kotlinx.coroutines.CancellationException) {
        // A handler that is cancelled ends its link with a close: say who cancelled it, the first few times.
        Stats.add("srv.$kind.cancelled")
        if (Stats.get("srv.$kind.cancelled") <=
            3
        ) {
            println(
                "CANCELLED ${stamp()} server $kind plan=${st.plan} frames=${st.dataFrames}: ${e.message} cause=${e.cause}\n" +
                    e
                        .stackTraceToString()
                        .lineSequence()
                        .take(14)
                        .joinToString("\n"),
            )
        }
        throw e
    } finally {
        if ((st.flags and F_HEARTBEAT) != 0) Watchtower.pingGone(st.conn)
        Stats.add("srv.active", -1)
        val ms = (System.nanoTime() - t0) / 1_000_000
        Stats.add("srv.$kind.lifeMs", ms)
    }
}

private suspend fun <L> serverEnd(
    link: L,
    st: SrvState,
    ender: Ender,
) where L : ByteIn, L : ByteOut {
    if (st.plan == Plan.SERVER_ENDS) {
        val bye = buildFrame(T_BYE, st.conn, st.dataBytes, 0, st.dataFrames)
        link.write(bye, Deadline.Within(20.seconds))
        bye.freeIfNeeded()
    }
    Stats.add("srv.${st.kind}.serverEnd.${st.variant}")
    when (st.variant) {
        Variant.CLOSE -> ender.close()
        Variant.DOUBLE_CLOSE -> {
            ender.close()
            ender.close()
        }
        Variant.ABORT -> ender.abort()
        Variant.THROW -> throw IllegalStateException("soak-induced handler failure")
        else -> ender.closeConnectionNow()
    }
}

private suspend fun <L> push(
    link: L,
    st: SrvState,
    kind: String,
) where L : ByteIn, L : ByteOut {
    var seq = 1L
    val max = if (st.n == 0L) Long.MAX_VALUE else st.n
    val t0 = System.nanoTime()
    while (seq <= max) {
        val len = randomSize()
        val f = buildFrame(T_DATA, st.conn, seq, len, 0)
        val w = deadlined("server $kind push write", 20.seconds) { link.write(f, Deadline.Within(20.seconds)) }
        f.freeIfNeeded()
        var failed: Failure? = null
        w.fold({ }, { failed = it })
        if (failed != null) {
            Stats.add("srv.$kind.push.end.${failed!!::class.simpleName}")
            break
        }
        seq++
        Stats.add("srv.$kind.pushed")
        // On loopback every write completes inline, so this loop never suspends: a few of them held every processor of the server and
        // the TLS handshakes waited 10 s for a turn.
        yield()
    }
    Stats.add("srv.$kind.pushMs", (System.nanoTime() - t0) / 1_000_000)
}

/** Reads and discards until the link ends or [limit] passes with nothing; answers how it ended. */
suspend fun <L : ByteIn> drain(
    link: L,
    limit: Duration,
): Failure {
    while (true) {
        var failed: Failure? = null
        link.read(Deadline.Within(limit)) { skip() }.fold({ }, { failed = it })
        failed?.let { return it }
    }
}
