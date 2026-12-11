package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.quiche.core.conn.ArmedDeadline
import com.ditchoom.quic.quiche.core.conn.LingerView
import com.ditchoom.quic.quiche.core.edge.CoreServer
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.Wire
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.transport.loop.LoopPort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Each connection [demux] still routes: its life, its linger's wire and end against now, and the deadline it holds. */
internal fun routedEvidence(demux: Demux): String = demux.routedViews().joinToString("; ", "[", "]") { describe(it) }

/**
 * Waits until [server] routes no connection, or until [SERVE_GRACE] has passed both since the wait began and since the
 * latest linger end a routed connection held: a drain of three PTOs lasts as long as the path's RTT made it, so the
 * wait follows the connections' own ends and has no fixed length. Each look is taken on the server's loop. The caller
 * asserts.
 */
internal suspend fun awaitRoutesLeft(server: CoreServer) {
    val started = TimeSource.Monotonic.markNow()
    var until = SERVE_GRACE
    while (started.elapsedNow() < until) {
        val seen = CompletableDeferred<Routed>()
        server.loop.port.submit(ReadRouted(server.parts, seen))
        when (val routed = seen.await()) {
            is Routed.Nothing, is Routed.LoopStopped -> return
            is Routed.Connections -> {
                val latest = routed.latestLingerLeft
                if (latest > Duration.ZERO) until = maxOf(until, started.elapsedNow() + latest + SERVE_GRACE)
            }
        }
        delay(POLL)
    }
}

/** What the server's loop routed when it looked. */
private sealed interface Routed {
    data object Nothing : Routed

    /** The latest linger end any of them still holds; zero when none holds one. */
    class Connections(
        val latestLingerLeft: Duration,
    ) : Routed

    data object LoopStopped : Routed
}

/** Reads, on the loop, what [demux] routes. */
private class ReadRouted(
    private val demux: Demux,
    private val seen: CompletableDeferred<Routed>,
) : LoopWork() {
    override fun run(port: LoopPort<LoopWork, ConnEnd>) {
        val views = demux.routedViews()
        seen.complete(if (views.isEmpty()) Routed.Nothing else Routed.Connections(views.maxOf { lingerLeft(it) }))
    }

    override fun gone(end: ConnEnd) {
        seen.complete(Routed.LoopStopped)
    }
}

/** How long the connection's linger still holds its ids; zero when it holds no linger end. */
private fun lingerLeft(view: LingerView): Duration =
    when (val w = view.wire) {
        is Wire.Answering -> (w.until - view.now).nanoseconds
        is Wire.Silent -> (w.until - view.now).nanoseconds
        is Wire.Quiet, is Wire.Sending, is Wire.Draining, is Wire.Done -> Duration.ZERO
    }

/** What a loop gets to serve a due deadline, or a peer's close in flight, through a multi-second emulator stall. */
private val SERVE_GRACE = 10.seconds

private val POLL = 100.milliseconds

internal fun describe(view: LingerView): String {
    val life =
        when (val at = view.life) {
            is Life.Running -> "Running"
            is Life.Flushing -> "Flushing"
            is Life.Handed -> "Handed"
            is Life.Lingering -> "Lingering(${at.end::class.simpleName})"
            is Life.Ended -> "Ended(${at.end::class.simpleName})"
        }
    val wire =
        when (val w = view.wire) {
            is Wire.Answering -> "Answering, ends in ${(w.until - view.now) / MS} ms"
            is Wire.Silent -> "Silent, ends in ${(w.until - view.now) / MS} ms"
            is Wire.Quiet, is Wire.Sending, is Wire.Draining, is Wire.Done -> w::class.simpleName
        }
    val deadline =
        when (val d = view.deadline) {
            is ArmedDeadline.Unarmed -> "no deadline armed"
            is ArmedDeadline.Due -> "deadline due in ${d.after.inWholeMilliseconds} ms"
        }
    return "$life, $wire, $deadline"
}

private const val MS = 1_000_000L
