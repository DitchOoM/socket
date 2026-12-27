@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.udp

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSData
import platform.Network.nw_connection_t
import platform.posix.EADDRINUSE
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Who hears what one receive of a [NwUdpConnection] came to. It is told on Network.framework's queue, one call per receive, by a call and not
 * by a value handed over: a datagram that arrives allocates nothing in Kotlin for it.
 */
internal interface NwReceiveSink {
    /** A datagram arrived (possibly an empty one). */
    fun datagram(content: NSData)

    /** The connection was cancelled or failed: every later receive says so too. */
    fun ended(
        domain: Int,
        code: Int,
    )
}

/** A state change as the shim tells it (`nw_udp_set_state_handler`), less the error's text and the time. */
internal fun interface NwStateHandler {
    fun changed(
        code: Int,
        domain: Int,
        errorCode: Int,
        pathStatus: Int,
        unsatisfiedReason: Int,
    )
}

/**
 * A ready Network.framework UDP connection to one peer, replaced by another to the same peer when it delivers nothing more.
 *
 * UDP has no end of what a peer sends, so a receive that completes with no content and no error is told to the [NwReceiveSink] as a datagram
 * without bytes, never as an end. The connection is cancelled then and a new one to the same peer
 * takes its place, from the same local port, which is what a peer (a QUIC server) knows this end by. A send or receive asked for meanwhile is
 * the new one's.
 *
 * The local port is free a moment after the old connection says `cancelled`, so the new one may be told that it is in use: it tries
 * again after a pause that doubles, [PORT_TRIES] times, and then takes any port, which a peer sees as it sees a NAT that forgot its mapping:
 * another socket can hold the port on another address of the host. What was given to be sent meanwhile is lost with the connection that asked
 * for the port, as UDP may lose it. When any port is refused as in use too, that is the end of the connection (`failed`).
 * The iOS simulator gives no connection the port it asks for, so there it is another port each time.
 *
 * One receive at a time, as its two owners have it. A replacement starts only from a receive, so there is one at a time of those too.
 */
internal class NwUdpConnection(
    first: NwUdpWire,
    /**
     * Who hears of the state of whichever connection carries. `failed` ends every later receive: whoever hears it cancels this and ends its own
     * receive that waits. `cancelled` comes once after [cancel], when no connection is left.
     */
    private val state: NwStateHandler,
    /** Who hears of the route of whichever connection carries. */
    private val path: (Long) -> Unit,
) {
    private sealed interface Standing {
        val wire: NwUdpWire

        /** [wire] is started and carries. */
        class Open(
            override val wire: NwUdpWire,
        ) : Standing

        /** [wire] takes over: it is started once the one before it is cancelled. Until it is, a [cancel] is for whoever starts it to carry out. */
        class Changing(
            override val wire: NwUdpWire,
            /** How often a connection found the port still in use. */
            val portTry: Int,
        ) : Standing

        class Cancelled(
            override val wire: NwUdpWire,
        ) : Standing
    }

    private val standing = AtomicReference<Standing>(Standing.Open(first))

    /** Replacements of the last [TOGETHER_NANOS], since the last datagram with content. */
    private val inARow = AtomicInt(0)

    private val answers =
        object : NwWireAnswers {
            override fun content(
                from: NwUdpWire,
                sink: NwReceiveSink,
                content: NSData,
            ) {
                inARow.store(0)
                sink.datagram(content)
            }

            override fun nothing(
                from: NwUdpWire,
                sink: NwReceiveSink,
            ) = if (carries(from)) replaceFor(sink, from) else unanswered(sink, from, domain = 0, code = 0)

            override fun refused(
                from: NwUdpWire,
                sink: NwReceiveSink,
                domain: Int,
                code: Int,
            ) = unanswered(sink, from, domain, code)
        }

    /** The connection to send on now. */
    val connection: nw_connection_t get() = standing.load().wire.connection

    init {
        watch(first, portTry = 0)
    }

    /** Asks for one datagram; [sink] is told once, on Network.framework's queue. */
    fun receive(sink: NwReceiveSink) {
        standing.load().wire.receive(sink, answers)
    }

    /** Ends the connection, whichever carries now or is about to. */
    fun cancel() {
        while (true) {
            val now = standing.load()
            if (now is Standing.Cancelled) return
            if (standing.compareAndSet(now, Standing.Cancelled(now.wire))) {
                if (now is Standing.Open) now.wire.cancel()
                return
            }
        }
    }

    private fun carries(wire: NwUdpWire): Boolean = standing.load().let { it !is Standing.Cancelled && it.wire === wire }

    /**
     * Puts another connection in the place of [asked] and tells [sink] of the datagram without bytes. The first [AT_ONCE] replacements that come
     * close together begin at once; further ones wait 1 ms, then twice as long each time, up to 8 ms. [asked] goes on sending meanwhile.
     */
    private fun replaceFor(
        sink: NwReceiveSink,
        asked: NwUdpWire,
    ) {
        val replace = { if (replaced(asked)) sink.datagram(EMPTY) else unanswered(sink, asked, domain = 0, code = 0) }
        val before = inARow.fetchAndAdd(1)
        asked.after(TOGETHER_NANOS, ::oneLongAgo)
        if (before < AT_ONCE) replace() else asked.after(FIRST_PAUSE_NANOS shl minOf(before - AT_ONCE, MOST_DOUBLINGS), replace)
    }

    private fun oneLongAgo() {
        while (true) {
            val now = inARow.load()
            if (now == 0 || inARow.compareAndSet(now, now - 1)) return
        }
    }

    /** [asked] has no datagram for [sink]: the one that took its place meanwhile is asked, which has not been, or this is the end. */
    private fun unanswered(
        sink: NwReceiveSink,
        asked: NwUdpWire,
        domain: Int,
        code: Int,
    ) {
        val now = standing.load()
        if (now !is Standing.Cancelled && now.wire !== asked) receive(sink) else sink.ended(domain, code)
    }

    /** Puts a new connection in the place of [old]; false when this one was cancelled or none can be made. */
    private fun replaced(
        old: NwUdpWire,
        portTry: Int = 0,
    ): Boolean {
        if (!carries(old)) return false
        val next =
            when (val made = old.inPlaceOf(keepPort = portTry < PORT_TRIES)) {
                is NwReplacement.Made -> made.wire
                NwReplacement.None -> return false
            }
        val changing = Standing.Changing(next, portTry)
        while (true) {
            val now = standing.load()
            // Lost to a cancel: the connection was never started and nothing hangs on it, so there is nothing to cancel.
            if (now is Standing.Cancelled || now.wire !== old) return false
            if (standing.compareAndSet(now, changing)) break
        }
        old.onState { code, _, _, _, _ -> if (code == NW_STATE_CANCELLED) takeOver(changing) }
        old.cancel()
        return true
    }

    /** The one before is cancelled: the next is started, or, with a [cancel] meanwhile, is not needed. */
    private fun takeOver(changing: Standing.Changing) {
        if (standing.load() is Standing.Cancelled) {
            // It was never started and never watched, so it has no `cancelled` of its own to tell and goes with this object.
            state.changed(NW_STATE_CANCELLED, 0, 0, NW_PATH_SATISFIED, NW_UNSATISFIED_NO_REASON)
            return
        }
        watch(changing.wire, changing.portTry)
        changing.wire.start()
        if (standing.compareAndSet(changing, Standing.Open(changing.wire))) return
        // A cancel that came during the start left the connection to this.
        if (standing.load() is Standing.Cancelled) changing.wire.cancel()
    }

    /** Tells of [wire]'s state and path for as long as it carries; [portTry] counts how often its port was still in use, until it has one. */
    private fun watch(
        wire: NwUdpWire,
        portTry: Int,
    ) {
        val tries = AtomicInt(portTry)
        val afterThem = AtomicReference(if (portTry > PORT_TRIES) AfterTheTries.TheEnd else AfterTheTries.AnyPort)
        wire.onState { code, domain, errorCode, pathStatus, unsatisfiedReason ->
            if (standing.load().wire !== wire) return@onState
            val inUse = code == NW_STATE_WAITING && domain == NW_ERROR_DOMAIN_POSIX && errorCode == EADDRINUSE
            if (inUse) {
                portStillInUse(wire, tries.fetchAndAdd(1), afterThem.load())
            } else {
                // It has a port: one refused later, as when the route moves, is a new wait with all its tries.
                if (code == NW_STATE_READY) {
                    afterThem.store(AfterTheTries.AnyPort)
                    tries.store(0)
                }
                state.changed(code, domain, errorCode, pathStatus, unsatisfiedReason)
            }
        }
        wire.onPath { signature -> if (standing.load().wire === wire) path(signature) }
    }

    private fun portStillInUse(
        wire: NwUdpWire,
        portTry: Int,
        afterThem: AfterTheTries,
    ) {
        if (portTry < PORT_TRIES) {
            wire.after(FIRST_PAUSE_NANOS shl portTry, wire::tryAgain)
            return
        }
        val over =
            when (afterThem) {
                AfterTheTries.TheEnd -> true
                // Told once more than the tries: whoever heard the one before is replacing it.
                AfterTheTries.AnyPort -> portTry == PORT_TRIES && !replaced(wire, portTry + 1)
            }
        if (over && carries(wire)) {
            // This one asked for any port and got none, or no connection can be made that does: nothing would ever have it try again.
            state.changed(NW_STATE_FAILED, NW_ERROR_DOMAIN_POSIX, EADDRINUSE, NW_PATH_SATISFIED, NW_UNSATISFIED_NO_REASON)
        }
    }

    /** What a port that is still in use after [PORT_TRIES] tries comes to. */
    private enum class AfterTheTries {
        /** Another connection takes any port. */
        AnyPort,

        /** This one took any port and has carried nothing yet. */
        TheEnd,
    }

    private companion object {
        val EMPTY = NSData()

        /** Pauses of 1, 2, 4, 8 and 16 ms before the port is given up. */
        const val PORT_TRIES = 5
        const val FIRST_PAUSE_NANOS = 1_000_000L

        /** How many replacements that come close together begin without a pause. */
        const val AT_ONCE = 3

        /** How long a replacement counts as close to the next. */
        const val TOGETHER_NANOS = 64_000_000L

        /** How often the pause before a further one doubles: 1 ms becomes 8 ms. */
        const val MOST_DOUBLINGS = 3
    }
}
