package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.core.loop.LoopIo
import com.ditchoom.quic.quiche.core.sched.CallerLanes
import com.ditchoom.quic.quiche.core.sched.CallerSend
import com.ditchoom.quic.quiche.core.sched.callerLanesOf
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.toPeerKey
import com.ditchoom.quic.tuning.UdpBatching

/** Where a server's datagrams come from: a socket it binds and owns, or a channel the caller lent and keeps. */
internal sealed interface ServerPort {
    class Bound(
        val bind: PeerKey,
    ) : ServerPort

    /** The caller's channel, shared with whatever else runs on its port: the server never closes it. */
    class Lent(
        val channel: LentChannel,
    ) : ServerPort

    /** The caller's link, read and written by the loop itself: the server never closes it. */
    class Given(
        val link: GivenLink,
    ) : ServerPort
}

/** The address a server on [this] port is reached at: the one it binds, or the lent channel's. */
internal fun ServerPort.localKey(): PeerKey =
    when (this) {
        is ServerPort.Bound -> bind
        is ServerPort.Lent -> channel.local.toPeerKey()
        is ServerPort.Given -> link.local
    }

/** The socket a server on [this] port serves on: unconnected, bound on [io]'s stack, or the lent channel. */
internal fun ServerPort.open(
    io: LoopIo,
    buffers: SocketBuffers,
    ceiling: UdpBatching,
    factory: BufferFactory,
): StackSocket =
    when (this) {
        is ServerPort.Bound ->
            openServerLink(io, bind, buffers, ceiling)
        is ServerPort.Lent -> StackSocket.Lent(channel, LentPeers.Every, channel.local.toPeerKey(), factory)
        is ServerPort.Given -> StackSocket.Given(link, PeerKey.Unknown)
    }

/** The [count] lanes a server's callers send from, made by [make]; none on a lent channel, where only the loop sends. */
internal fun ServerPort.lanesOf(
    count: Int,
    make: (index: Int) -> CallerSend,
): CallerLanes =
    when (this) {
        is ServerPort.Bound -> callerLanesOf(count, make)
        is ServerPort.Lent, is ServerPort.Given -> CallerLanes.None
    }
