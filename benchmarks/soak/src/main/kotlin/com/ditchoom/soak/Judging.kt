package com.ditchoom.soak

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.WireCode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.LongAdder

/**
 * A listener the server stopped on purpose and started again. [endMs] is [OPEN] while the restart is still running: the server writes
 * the window down before it closes the listener, so an end that the close itself caused is never earlier than [startMs].
 */
class BounceWindow(
    val kind: String,
    val startMs: Long,
    val endMs: Long,
) {
    companion object {
        const val OPEN = Long.MAX_VALUE
    }
}

/** The rules that say whether an end is explained by a recorded fact. Pure: no clock, no process state. */
object Judging {
    /**
     * How long after the listener is up again an end may still be noticed. Both programs run on one machine and read one clock, and a
     * CONNECTION_CLOSE sent at the close reaches the peer at once; this only covers the client being descheduled between the arrival and
     * the moment it stamps the end.
     */
    const val NOTICE_AFTER_RESTART_MS = 2_000L

    /** One line of the server's BOUNCES answer: `kind startMs endMs`, the end being `-` while the restart runs. */
    fun parseWindow(line: String): BounceWindow? {
        val x = line.split(' ')
        if (x.size != 3) return null
        val start = x[1].toLongOrNull() ?: return null
        val end = if (x[2] == "-") BounceWindow.OPEN else x[2].toLongOrNull() ?: return null
        return BounceWindow(x[0], start, end)
    }

    /** A QUIC stream that ended with the peer's CONNECTION_CLOSE carrying NO_ERROR (code 0): what a listener that is stopped sends. */
    fun isPeerClosedNoError(end: Failure?): Boolean = end is End.PeerClosed && (end.code as? WireCode)?.wire == 0L

    /** True when [atMs] lies from the start of a restart of [kind] to [NOTICE_AFTER_RESTART_MS] after its end (or while it is open). */
    fun inRestart(
        kind: String,
        atMs: Long,
        windows: List<BounceWindow>,
    ): Boolean =
        windows.any { w ->
            w.kind == kind &&
                atMs >= w.startMs &&
                (w.endMs == BounceWindow.OPEN || atMs <= w.endMs + NOTICE_AFTER_RESTART_MS)
        }

    /** An end noticed at [atMs] on a [kind] link: a counted, named outcome only when it is a NO_ERROR close inside a restart of that listener. */
    fun isExpectedRestartClose(
        kind: String,
        end: Failure?,
        atMs: Long,
        windows: List<BounceWindow>,
    ): Boolean = isPeerClosedNoError(end) && inRestart(kind, atMs, windows)

    /**
     * A server that resets sends the reset once. macOS drops the second reset of a flow that comes within net.inet.tcp.rst_rlc_bucket_ms
     * of the first: a reset sent soon after data the client's kernel has not acknowledged is not exact, the client's kernel asks for
     * confirmation, and the confirming reset is the one that is dropped. The client's end then stays established for good. It is the system's
     * loss, so it is named, not failed, and only where it can be shown: on macOS, for the server's ABORT or THROW, with every frame back,
     * and the kernel still holding a client end with no server end. Anywhere else the same stall is a failure.
     */
    fun resetLostBySystem(
        isMac: Boolean,
        serverEnds: Boolean,
        variant: Int,
        outstandingFrames: Int,
        kernelOrphans: List<String>,
    ): Boolean =
        isMac &&
            serverEnds &&
            (variant == Variant.ABORT || variant == Variant.THROW) &&
            outstandingFrames == 0 &&
            kernelOrphans.isNotEmpty()

    val IS_MAC: Boolean = System.getProperty("os.name").orEmpty().startsWith("Mac")
}

/** Outcomes that are counted and named, never failures, and why each is allowed: the end of the run prints them beside the failures. */
object Expected {
    private val counts = ConcurrentHashMap<String, LongAdder>()

    fun add(name: String) = counts.computeIfAbsent(name) { LongAdder() }.increment()

    fun all(): Map<String, Long> = counts.mapValues { it.value.sum() }.toSortedMap()
}

/**
 * QUIC ends that look like a failure unless a listener restart explains them. They wait here and are judged against the server's list of
 * restarts a phase at a time ([judge]): inside a restart window of that listener it is the counted outcome `QuicRestartClosed.<kind>`,
 * outside it is the failure it would have been.
 */
object RestartEnds {
    class Entry(
        val kind: String,
        val failureKind: String,
        val atMs: Long,
        val end: Failure?,
        val detail: String,
    )

    private val pending = ConcurrentLinkedQueue<Entry>()

    /** Records [detail] as failure [failureKind], once the restart list can say whether it is an expected end. */
    fun add(
        kind: String,
        failureKind: String,
        end: Failure?,
        detail: String,
    ) {
        pending.add(Entry(kind, failureKind, System.currentTimeMillis(), end, detail))
    }

    /** Judges what is older than [cutoffMs]. */
    fun judge(
        windows: List<BounceWindow>,
        cutoffMs: Long,
    ) {
        val it = pending.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.atMs >= cutoffMs) continue
            it.remove()
            if (Judging.isExpectedRestartClose(e.kind, e.end, e.atMs, windows)) {
                Expected.add("QuicRestartClosed.${e.kind}.${e.failureKind}")
            } else {
                Failures.record(e.failureKind, e.detail)
            }
        }
    }
}

/** [a] + [b] that stays [Long.MAX_VALUE] for a window that is still open. */
fun saturatingPlus(
    a: Long,
    b: Long,
): Long = if (a == BounceWindow.OPEN) a else a + b
