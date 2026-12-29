@file:OptIn(ExperimentalSansIoApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Clocks
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.Joined
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.LinkTurn
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.tell
import com.ditchoom.transport.BesideVpn
import com.ditchoom.transport.BufferSeat
import com.ditchoom.transport.Buffers
import com.ditchoom.transport.ConnectFailed
import com.ditchoom.transport.ConnectTiming
import com.ditchoom.transport.Connected
import com.ditchoom.transport.ConnectionNetwork
import com.ditchoom.transport.Ended
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.LinkTotals
import com.ditchoom.transport.VpnSeen
import com.ditchoom.transport.tls.Tls
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Instant
import kotlin.time.TimeMark

/** What a link counts for its observer: [Off] counts nothing. */
@InternalSocketApi
interface LinkCounts {
    /** [bytes] arrived. */
    fun received(bytes: Long)

    /** [bytes] were written. */
    fun sent(bytes: Long)

    /** Our direction ended (a FIN). */
    fun halfClosed() = Unit

    object Off : LinkCounts {
        override fun received(bytes: Long) = Unit

        override fun sent(bytes: Long) = Unit
    }
}

/**
 * The facts of one dial of a session over a transport: the link [Joined] to its session, then [Connected] when it opens
 * and [Ended] when it ends, or [ConnectFailed] when it never opened. Exactly one start and one end however the dial
 * ends (the peer closing, our close, a failure, a cancellation, a dial that failed), because the state moves once.
 */
@InternalSocketApi
@OptIn(InternalSansIoApi::class)
class SocketLinkTurn private constructor(
    private val watch: Watch.On,
    private val at: Where.Link,
    private val clocks: Clocks,
) : LinkTurn,
    LinkCounts {
    private val began: TimeMark = clocks.marks.markNow()
    private val startedAt: Instant = clocks.wall.now()
    private val tls = AtomicReference<Tls>(Tls.None)
    private val bytesIn = AtomicLong(0L)
    private val bytesOut = AtomicLong(0L)
    private val state = AtomicReference<State>(State.Dialing)
    private val memory = AtomicReference<Memory>(Memory.Unseated)

    /** What this dial's memory is: the config's own factory, or the connection's [BufferSeat] over it. */
    private sealed interface Memory {
        object Unseated : Memory

        class Seated(
            val seat: BufferFactory,
        ) : Memory
    }

    /**
     * The memory this dial's connection takes from: [factory] itself unless somebody observes [Buffers], else the connection's own
     * [BufferSeat] over it, whose totals are told right after this dial's end. Before the dial opens its socket.
     */
    fun seated(factory: BufferFactory): BufferFactory {
        val seat = BufferSeat.of(factory, watch, at)
        if (seat !== factory) memory.store(Memory.Seated(seat))
        return seat
    }

    private fun finished() {
        val now = memory.load()
        if (now is Memory.Seated) BufferSeat.finish(now.seat)
    }

    private sealed interface State {
        object Dialing : State

        class Up(
            val since: TimeMark,
        ) : State

        object Done : State
    }

    /** The link the dial made negotiated [tls]; told in [Connected]. Before [up]. */
    fun negotiated(tls: Tls) = this.tls.store(tls)

    override fun received(bytes: Long) {
        bytesIn.addAndFetch(bytes).let { }
        watch.tell(Tcp, Level.Debug) { Received(at, bytes.bytes) }
    }

    override fun sent(bytes: Long) {
        bytesOut.addAndFetch(bytes).let { }
        watch.tell(Tcp, Level.Debug) { Sent(at, bytes.bytes) }
    }

    /** A VPN, or what may be one, came up beside [network], which this dial's link is on. */
    fun besideVpn(
        network: ConnectionNetwork,
        vpn: VpnSeen,
    ) = watch.tell(Tcp, Level.Warning) { BesideVpn(network, vpn, at) }

    override fun halfClosed() {
        watch.tell(Tcp, Level.Debug) { HalfClosed(at) }
    }

    override fun up() {
        val now = clocks.marks.markNow()
        if (state.compareAndSet(State.Dialing, State.Up(now))) {
            watch.tell { Connected(timing(), tls.load(), at) }
        }
    }

    override fun over(end: Failure) {
        while (true) {
            when (val seen = state.load()) {
                State.Dialing ->
                    if (state.compareAndSet(seen, State.Done)) {
                        watch.tell { ConnectFailed(end, timing(), at) }
                        finished()
                        return
                    }
                is State.Up ->
                    if (state.compareAndSet(seen, State.Done)) {
                        val closed = end.asEnd()
                        watch.tell { Ended(closed, LinkTotals(bytesIn.load().bytes, bytesOut.load().bytes), seen.since.elapsedNow(), at) }
                        finished()
                        return
                    }
                State.Done -> return
            }
        }
    }

    private fun timing(): ConnectTiming = ConnectTiming(startedAt, began.elapsedNow(), emptyList())

    override fun toString(): String = "SocketLinkTurn($at)"

    companion object {
        /**
         * The turn of [session]'s next dial on [transport], watched by [watch] as [kind] (`tcp`) links: [LinkTurn.None] when
         * nobody watches. The facts are made as the transport shows them ([Transport.disclosure]).
         */
        fun of(
            transport: Transport,
            watch: Watch,
            clocks: Clocks,
            kind: String,
            session: Driven,
        ): LinkTurn =
            when (watch) {
                Watch.Off -> LinkTurn.None
                is Watch.On -> {
                    val shown = watch.withDisclosure(transport.disclosure(watch.disclosure))
                    val link = LinkNames.next(kind)
                    shown.tell { Joined(session.at, link) }
                    SocketLinkTurn(shown, link, clocks)
                }
            }
    }
}
