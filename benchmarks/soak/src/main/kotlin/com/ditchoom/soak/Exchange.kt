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

/** How long a link whose write failed is still read, to learn how its read side ended. */
const val READ_END_GRACE_MS = 3_000L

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
        if (!ok) {
            // The write failed first. The reader is not cancelled at once: the read side of the same link is given a moment to say how it
            // ended, so `read=none` means the read side did not end in that time, not that the harness stopped looking.
            kotlinx.coroutines.withTimeoutOrNull(READ_END_GRACE_MS) { reader?.join() }
            reader?.cancel()
        } else {
            reader?.join()
        }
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
 * The sockets of the soak's own two processes (`lsof -nP -a -p <server>,<client> -iTCP`), read only when a stall or an idle link asks: an
 * ESTABLISHED socket of one process whose mirror (the same pair seen from the other end) no process of ours holds. A reset that was lost
 * leaves exactly that, and nothing else in the process can see it.
 *
 * What this cannot see: a socket its process has closed but the kernel still keeps (FIN_WAIT, TIME_WAIT, a lingering end) has no descriptor,
 * so it looks gone, and the other end of it looks like an orphan. That is why the result is used only for the server's ABORT and the client's
 * abort after writing, where a reset (not a graceful close) ended the link, never for a graceful close. The server's THROW is left out: the
 * library ends it with a graceful close (it always ended as PeerFinished in the 60-minute run).
 */
object KernelView {
    /** The server port of each kind (`tcp`, `tls`), set by both programs at start. */
    @Volatile
    var portOf: Map<String, String> = emptyMap()

    /** The process id of the other program: the client knows the server's from its property, the server learns the client's over the control connection. */
    @Volatile
    var otherPid: Long = -1

    private val ports: Set<String> get() = portOf.values.toSet()

    /** One TCP socket of ours as lsof prints it: `local->remote (STATE)` or `local (LISTEN)`. */
    class Sock(
        val local: String,
        val remote: String?,
        val state: String,
    ) {
        val localPort: String get() = local.substringAfterLast(':')
        val remotePort: String? get() = remote?.substringAfterLast(':')
    }

    private val NAME = Regex("""TCP\s+(\S+?)(?:->(\S+))?\s+\((\w+)\)""")

    /** The sockets in an `lsof -nP -iTCP` listing (the header and anything else is skipped). */
    fun parse(lines: List<String>): List<Sock> =
        lines.mapNotNull { l -> NAME.find(l)?.let { m -> Sock(m.groupValues[1], m.groupValues[2].ifEmpty { null }, m.groupValues[3]) } }

    /** The ports in LISTEN state. */
    fun listeningPorts(socks: List<Sock>): Set<String> = socks.filter { it.state == "LISTEN" }.map { it.localPort }.toSet()

    /** True when [socks] show every one of [ports] listening: the proof that the list is the real one. */
    fun showsAllListening(
        socks: List<Sock>,
        ports: Set<String>,
    ): Boolean = ports.isNotEmpty() && listeningPorts(socks).containsAll(ports)

    private fun mirrorHeld(
        socks: List<Sock>,
        s: Sock,
    ): Boolean = socks.any { it.local == s.remote && it.remote == s.local }

    /** Client ends to server port [port] that are ESTABLISHED while no socket of ours holds the server's end, as `clientPort->serverPort`. */
    fun clientOrphans(
        socks: List<Sock>,
        port: String,
    ): List<String> =
        socks
            .filter { it.state == "ESTABLISHED" && it.remotePort == port && it.localPort != port && !mirrorHeld(socks, it) }
            .map { "${it.localPort}->$port" }

    /** Server ends on [port] that are ESTABLISHED while no socket of ours holds the client's end, as `serverPort<-clientPort`. */
    fun serverOrphans(
        socks: List<Sock>,
        port: String,
    ): List<String> =
        socks
            .filter { it.state == "ESTABLISHED" && it.localPort == port && !mirrorHeld(socks, it) }
            .map { "$port<-${it.remotePort}" }

    private fun lsof(): List<String>? =
        try {
            val own = ProcessHandle.current().pid()
            val other = otherPid
            val pids = if (other > 0) "$own,$other" else "$own"
            val p = ProcessBuilder("lsof", "-nP", "-a", "-p", pids, "-iTCP").redirectErrorStream(true).start()
            val lines = p.inputStream.bufferedReader().readLines()
            p.waitFor()
            lines
        } catch (_: Exception) {
            null
        }

    /** The sockets of ours; null, never an empty list, when the list does not show our own listeners (a bounce stops one at a time). */
    private fun read(): List<Sock>? {
        val t0 = System.nanoTime()
        Stats.add("kernelView.calls")
        val lines = lsof()
        Stats.add("kernelView.us", (System.nanoTime() - t0) / 1000)
        val socks = lines?.let { parse(it) }
        if (socks == null || otherPid <= 0 || listeningPorts(socks).none { it in ports }) {
            Stats.add("kernelView.unreadable")
            return null
        }
        return socks
    }

    /**
     * Stops the program at once, exit status [EXIT_BLIND], when the list does not show the soak's own listeners (given a few seconds to come
     * up): a harness that cannot read it would judge every lost reset as "no orphans". The client's check needs the server up; the server's
     * only its own listeners, as the client is not known yet.
     */
    fun requireReadable() {
        repeat(20) {
            val socks = lsof()?.let { parse(it) } ?: emptyList()
            if (showsAllListening(socks, ports)) return
            Thread.sleep(500)
        }
        println("cannot read the kernel's connection list from this shell")
        System.out.flush()
        Runtime.getRuntime().halt(EXIT_BLIND)
    }

    const val EXIT_BLIND = 4

    /** Client ends of [kind] that are orphans; null when unreadable. */
    fun orphans(kind: String): List<String>? {
        val port = portOf[kind] ?: return emptyList()
        return read()?.let { clientOrphans(it, port) }
    }

    /** Server ends of [kind] that are orphans; null when unreadable. */
    fun serverOrphans(kind: String): List<String>? {
        val port = portOf[kind] ?: return emptyList()
        return read()?.let { serverOrphans(it, port) }
    }

    /** The count of ESTABLISHED sockets of ours on the tcp and tls ports (both ends), for the phase line; the text says so when unreadable. */
    fun establishedLine(): String {
        val socks = read() ?: return "kernel list unreadable"
        return "est=${socks.count { it.state == "ESTABLISHED" && (it.localPort in ports || it.remotePort in ports) }}"
    }
}
