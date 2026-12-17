package com.ditchoom.soak

import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ByteIn
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** `-Dsoak.lateReader=true`: the reader starts after the HELLO is written, not before. */
val LATE_READER = System.getProperty("soak.lateReader") == "true"

val connIds = AtomicLong(1)

/** A link id that says which transport it is for, so the server's list of the ids it saw end gracefully can be matched back. */
fun nextConn(kind: String): Long = (kindIndex(kind).toLong() shl 40) or connIds.getAndIncrement()

fun kindIndex(kind: String): Int =
    when (kind) {
        "tcp" -> 1
        "tls" -> 2
        "quic" -> 3
        else -> 4
    }

class Exp(
    val type: Int,
    val seq: Long,
    val len: Int,
    val extra: Long,
)

class ExchangeResult {
    var wrote: Failure? = null
    var readEnd: Failure? = null
    var framesSent = 0
    var bytesSent = 0L
    var echoed = 0
    var byeSent = false
    var byeEchoed = false
    var helloEchoed = false
}

/**
 * One conversation over any link: HELLO with [plan], then [frames] DATA frames (or until [stop] says so), at most [window] of them
 * unanswered, then a BYE when [sendBye]. When [expectEcho] every frame comes back and is checked in order and by content; with
 * [readUntilEnd] the reader goes on to the link's end (the server ends it). The caller ends the link.
 */
suspend fun <L> exchange(
    link: L,
    kind: String,
    conn: Long,
    plan: Int,
    variant: Int = 0,
    flags: Int = 0,
    n: Long = 0,
    frames: Int,
    maxLen: Int = MAX_LEN,
    thinkMs: Int = 0,
    window: Int = 3,
    sendBye: Boolean,
    expectEcho: Boolean,
    readUntilEnd: Boolean = false,
    stop: () -> Boolean = { false },
    ioLimit: Duration = 30.seconds,
    ins: ByteIn = link,
    outs: ByteOut = link,
): ExchangeResult where L : ByteIn, L : ByteOut {
    val res = ExchangeResult()
    val expected = ConcurrentLinkedQueue<Exp>()
    val slots = Semaphore(window)
    val verifier =
        FrameVerifier(
            "client $kind conn=$conn",
            onHeader = { h ->
                val e = if (plan == Plan.SERVER_ENDS && h.type == T_BYE) null else expected.poll()
                when {
                    plan == Plan.SERVER_ENDS && h.type == T_BYE ->
                        if (h.seq == res.bytesSent && h.extra == res.framesSent.toLong() && h.len == 0) {
                            null
                        } else {
                            "the server's BYE says ${h.extra} frames and ${h.seq} bytes, ${res.framesSent} and ${res.bytesSent} were sent"
                        }
                    e == null -> "frame came back that was never sent"
                    e.type != h.type || e.seq != h.seq || e.len != h.len || (e.type == T_BYE && e.extra != h.extra) ->
                        "came back type=${h.type} seq=${h.seq} len=${h.len} extra=${h.extra}, expected type=${e.type} seq=${e.seq} len=${e.len} extra=${e.extra}"
                    else -> null
                }
            },
            onFrame = { h ->
                when (h.type) {
                    T_HELLO -> res.helloEchoed = true
                    T_DATA -> {
                        res.echoed++
                        Stats.add("cli.$kind.echoed")
                        Stats.add("cli.$kind.echoedBytes", h.len.toLong())
                        slots.release()
                    }
                    T_BYE -> res.byeEchoed = true
                }
            },
        )
    coroutineScope {
        val readerGo = kotlinx.coroutines.CompletableDeferred<Unit>()
        if (!LATE_READER) readerGo.complete(Unit)
        val reader =
            if (expectEcho) {
                launch {
                    readerGo.await()
                    while (true) {
                        var failed: Failure? = null
                        val t0 = System.nanoTime()
                        ins
                            .read(Deadline.Within(ioLimit)) { verifier.feed(unguarded()) }
                            .fold({ }, { failed = it })
                        val f = failed
                        if (f != null) {
                            res.readEnd = f
                            if (f is DeadlinePassed) {
                                val waited = (System.nanoTime() - t0) / 1_000_000
                                FactTap.rings[kind]?.dumpRing("stall conn=$conn plan=$plan variant=$variant")
                                // Cause (macOS only; frames still outstanding are part of the abort, SO_LINGER 0 discards them): a reset sent within about 200 ms of data the peer's kernel has not yet acknowledged is not
                                // exact, so the client's kernel asks for confirmation, and it drops the second reset of the same flow that comes
                                // within net.inet.tcp.rst_rlc_bucket_ms. The client end stays established, no server end is left. Linux never does
                                // this, so there the same stall stays a failure (Judging.resetLostBySystem).
                                val orphans = if (Judging.IS_MAC) KernelView.orphans(kind) else emptyList()
                                if (orphans != null &&
                                    Judging.resetLostBySystem(Judging.IS_MAC, plan == Plan.SERVER_ENDS, variant, orphans)
                                ) {
                                    Expected.add("ResetLostBySystem.$kind")
                                    Stats.add("cli.$kind.serverEnds.$variant.ResetLostBySystem")
                                    println(
                                        "RESET_LOST client $kind conn=$conn variant=$variant waited=$waited ms, kernel still holds: ${orphans.joinToString()}",
                                    )
                                } else if (orphans == null) {
                                    Failures.record(
                                        "KERNEL_LIST_UNREADABLE",
                                        "client $kind conn=$conn plan=$plan variant=$variant: no echo for $waited ms, ${expected.size} outstanding, kernel list unreadable",
                                    )
                                } else {
                                    Failures.record(
                                        "ECHO_STALL",
                                        "client $kind conn=$conn plan=$plan variant=$variant: no echo for $waited ms, ${expected.size} outstanding, kernel orphans=${orphans.size}",
                                    )
                                }
                            }
                            return@launch
                        }
                        if (verifier.broken) return@launch
                        if (res.byeEchoed && !readUntilEnd) return@launch
                    }
                }
            } else {
                null
            }

        suspend fun put(
            type: Int,
            seq: Long,
            len: Int,
            extra: Long,
        ): Boolean {
            val f = buildFrame(type, conn, seq, len, extra)
            if (expectEcho) expected.add(Exp(type, seq, len, extra))
            val w = deadlined("client $kind write", ioLimit) { outs.write(f, Deadline.Within(ioLimit)) }
            f.freeIfNeeded()
            var failed: Failure? = null
            w.fold({ }, { failed = it })
            if (failed != null) {
                res.wrote = failed
                if (failed is DeadlinePassed) {
                    Failures.record(
                        "WRITE_STALL",
                        "client $kind conn=$conn: a write of $len bytes was not taken in $ioLimit",
                    )
                }
                return false
            }
            return true
        }

        var ok = put(T_HELLO, 0, 0, helloExtra(plan, variant, flags, n))
        readerGo.complete(Unit)
        var seq = 1L
        while (ok && res.framesSent < frames && !stop()) {
            if (expectEcho) {
                var gotSlot = false
                while (!gotSlot) {
                    gotSlot = kotlinx.coroutines.withTimeoutOrNull(1000) {
                        slots.acquire()
                        true
                    } ?: false
                    if (!gotSlot && (res.readEnd != null || verifier.broken)) {
                        ok = false
                        break
                    }
                }
                if (!ok) break
            }
            val len = minOf(maxLen, randomSize())
            res.framesSent++
            res.bytesSent += len
            ok = put(T_DATA, seq, len, 0)
            if (ok) {
                seq++
                Stats.add("cli.$kind.sent")
                Stats.add("cli.$kind.sentBytes", len.toLong())
                if (thinkMs > 0) delay(ThreadLocalRandom.current().nextLong(0, 2L * thinkMs + 1))
            }
        }
        if (ok && sendBye) {
            ok = put(T_BYE, res.bytesSent, 0, res.framesSent.toLong())
            res.byeSent = ok
        }
        if (!ok) reader?.cancel() else reader?.join()
    }
    return res
}

/** The class name of why a link ended, for counting. */
fun why(f: Failure?): String = if (f == null) "none" else (f::class.simpleName ?: "?")

fun isEnd(f: Failure?) = f is End

/** Rethrows a cancellation, so a scenario's catch-alls never swallow it. */
fun Throwable.rethrowCancel() {
    if (this is CancellationException) throw this
}

/**
 * The kernel's own list of this host's TCP connections (`netstat -an`), read only when a stall asks: the client ends that are still
 * established to one of the soak's server ports while no connection from that port to them exists any more. A reset that was lost leaves
 * exactly that, and nothing in the process can see it.
 */
object KernelView {
    /** The server port of each kind (`tcp`, `tls`), set by both programs at start. */
    @Volatile
    var portOf: Map<String, String> = emptyMap()

    private val ports: Set<String> get() = portOf.values.toSet()

    private class Ends(
        val serverPeers: HashSet<String> = HashSet(),
        val serverEstablished: ArrayList<Pair<String, String>> = ArrayList(),
        val clientLocals: HashSet<String> = HashSet(),
        val clientEstablished: ArrayList<Pair<String, String>> = ArrayList(),
    )

    private fun read(): Ends? =
        try {
            val t0 = System.nanoTime()
            Stats.add("kernelView.calls")
            val p = ProcessBuilder("netstat", "-an").redirectErrorStream(true).start()
            val lines = p.inputStream.bufferedReader().readLines()
            p.waitFor()
            Stats.add("kernelView.us", (System.nanoTime() - t0) / 1000)
            // blind from this shell (the list comes back without our own listeners): never judge on it
            if (Judging.IS_MAC && listeningPorts(lines).none { it in ports }) {
                Stats.add("kernelView.unreadable")
                return null
            }
            val e = Ends()
            for (l in lines) {
                val c = l.trim().split(Regex("\\s+"))
                if (c.size < 6 || !c[0].startsWith("tcp")) continue
                val lp = c[3].substringAfterLast('.').substringAfterLast(':')
                val fp = c[4].substringAfterLast('.').substringAfterLast(':')
                if (lp in ports) {
                    e.serverPeers.add(c[4])
                    if (c[5] == "ESTABLISHED") e.serverEstablished.add(c[4] to "$lp<-$fp")
                } else if (fp in ports) {
                    e.clientLocals.add(c[3])
                    if (c[5] == "ESTABLISHED") e.clientEstablished.add(c[3] to "$lp->$fp")
                }
            }
            e
        } catch (_: Exception) {
            null
        }

    /** The ports that a `netstat -an` list shows in LISTEN state. */
    fun listeningPorts(lines: List<String>): Set<String> {
        val out = HashSet<String>()
        for (l in lines) {
            val c = l.trim().split(Regex("\\s+"))
            if (c.size < 6 || !c[0].startsWith("tcp") || c[5] != "LISTEN") continue
            out.add(c[3].substringAfterLast('.').substringAfterLast(':'))
        }
        return out
    }

    /** True when [lines] show every one of [ports] listening: the proof that the list is the real one. */
    fun showsAllListening(
        lines: List<String>,
        ports: Set<String>,
    ): Boolean = ports.isNotEmpty() && listeningPorts(lines).containsAll(ports)

    /**
     * macOS only: stops the program at once, exit status [EXIT_BLIND], when the kernel's list does not show the soak's own listeners (given
     * a few seconds to come up): a harness that cannot read it would judge every lost reset as "no orphans".
     */
    fun requireReadable() {
        if (!Judging.IS_MAC) return
        repeat(20) {
            val lines =
                try {
                    val p = ProcessBuilder("netstat", "-an").redirectErrorStream(true).start()
                    p.inputStream
                        .bufferedReader()
                        .readLines()
                        .also { p.waitFor() }
                } catch (_: Exception) {
                    emptyList()
                }
            if (showsAllListening(lines, ports)) return
            Thread.sleep(500)
        }
        println("cannot read the kernel's connection list from this shell")
        System.out.flush()
        Runtime.getRuntime().halt(EXIT_BLIND)
    }

    const val EXIT_BLIND = 4

    /** Client ends to the server port of [kind] that are established with no server end left, as `clientPort->serverPort`; null when the kernel list is unreadable. */
    fun orphans(kind: String): List<String>? {
        val port = portOf[kind] ?: return emptyList()
        return read()?.let { e ->
            e.clientEstablished.filter { it.first !in e.serverPeers && it.second.endsWith("->$port") }.map { it.second }
        }
    }

    /** The reverse: server ends of [kind] that are established with no client end left, as `serverPort<-clientPort`; null when unreadable. */
    fun serverOrphans(kind: String): List<String>? {
        val port = portOf[kind] ?: return emptyList()
        return read()?.let { e ->
            e.serverEstablished.filter { it.first !in e.clientLocals && it.second.startsWith("$port<-") }.map { it.second }
        }
    }
}
