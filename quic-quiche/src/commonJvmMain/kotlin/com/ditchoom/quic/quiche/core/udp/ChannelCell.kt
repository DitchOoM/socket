@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.PathKey
import java.io.IOException
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.channels.DatagramChannel
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** The channel opened beside the carrying one while a move is open, the one a landed move left while it drains, or none. */
internal sealed interface SecondChannel {
    data object None : SecondChannel

    class Open(
        val channel: DatagramChannel,
        val ticket: SocketTicket,
    ) : SecondChannel

    /** Read, never written: a datagram for [ticket] goes nowhere. */
    class Left(
        val channel: DatagramChannel,
        val ticket: SocketTicket,
    ) : SecondChannel
}

/** A socket's channels as one reading: the carrying one and its ticket, and the second one beside it. */
internal class Channels(
    val held: DatagramChannel,
    val ticket: SocketTicket,
    val second: SecondChannel,
)

/**
 * The channel a socket's datagrams go through now, and the second one beside it while a client moves. The loop opens a second ([openBeside]) and promotes or closes
 * it; any thread sending reads them per send, and a send that met the old channel closed can tell ([replaced]),
 * because the cell no longer holds it as live.
 */
@Published
internal class ChannelCell(
    first: DatagramChannel,
) {
    private val current = AtomicReference(Channels(first, SocketTicket.FIRST, SecondChannel.None))

    fun load(): DatagramChannel = current.load().held

    /** The channels as one reading, for a send. */
    fun channels(): Channels = current.load()

    /** The second channel, while one is open. */
    fun second(): SecondChannel = current.load().second

    /**
     * Loop thread: opens a channel bound to [bind] on a port of its own, connected to the same peer, with the same buffer
     * sizes, pinned as [pin] says, beside the carrying one, and names it [ticket]; a second one still open is closed
     * first. The carrying channel is untouched.
     */
    fun openBeside(
        bind: InetSocketAddress,
        ticket: SocketTicket,
        pin: SocketPin,
    ): Beside {
        closeSecond()
        val was = current.load()
        return when (val opened = openBesideChannel(was.held, bind, pin)) {
            is BesideChannel.Made -> {
                current.store(Channels(was.held, was.ticket, SecondChannel.Open(opened.channel, ticket)))
                Beside.Opened(opened.local)
            }
            is BesideChannel.Refused -> Beside.Refused(opened.thrown)
            is BesideChannel.Unpinnable -> Beside.Unpinnable
            is BesideChannel.Unsupported -> Beside.Unsupported
        }
    }

    /**
     * Loop thread, with both channels out of the selector: the second channel carries, and the old one is left, read
     * until [closeSecond]. A send that read the channels before this store may still complete on the old one, as it
     * would have a moment earlier; none that reads them after does.
     */
    fun promote() {
        val was = current.load()
        val second =
            when (val now = was.second) {
                is SecondChannel.Open -> now
                is SecondChannel.Left, is SecondChannel.None -> return
            }
        current.store(Channels(second.channel, second.ticket, SecondChannel.Left(was.held, was.ticket)))
    }

    /** Loop thread, with the second channel out of the selector: closes it, open or left. */
    fun closeSecond() {
        val was = current.load()
        val channel =
            when (val second = was.second) {
                is SecondChannel.Open -> second.channel
                is SecondChannel.Left -> second.channel
                is SecondChannel.None -> return
            }
        current.store(Channels(was.held, was.ticket, SecondChannel.None))
        channel.close()
    }

    /** The second channel, for the selector, once one is open or left; the carrying one otherwise. */
    fun secondChannel(): DatagramChannel =
        when (val now = current.load().second) {
            is SecondChannel.Open -> now.channel
            is SecondChannel.Left -> now.channel
            is SecondChannel.None -> load()
        }

    /** Whether [used] is no longer the carrying channel since a sender read it (a promotion carried the second): its failure is the swap's, not the socket's. */
    fun replaced(used: DatagramChannel): Boolean = current.load().held !== used
}

/** [channel] pinned as [pin] says, before it binds: the default route needs nothing, and a network handle is `qnet`'s. */
internal fun pinned(
    channel: DatagramChannel,
    pin: SocketPin,
): Pinning =
    when (pin) {
        is SocketPin.Default -> Pinning.Pinned
        is SocketPin.Network ->
            when (val handle = pin.handle) {
                is PinHandle.Channel -> handle.pin(channel)
                is PinHandle.NetworkHandle -> Pinning.Unpinnable
            }
    }

/** What opening a channel beside a carrying one made. */
internal sealed interface BesideChannel {
    /** A channel bound at [local], non-blocking, connected to the carrying one's peer. */
    class Made(
        val channel: DatagramChannel,
        val local: PathKey,
    ) : BesideChannel

    class Refused(
        val thrown: Thrown,
    ) : BesideChannel

    data object Unpinnable : BesideChannel

    /** A channel bound to an internet address that reports none cannot carry a path. */
    data object Unsupported : BesideChannel
}

/**
 * A channel bound to [bind] on a port of its own, connected to [carrying]'s peer, with its buffer sizes, pinned as [pin]
 * says: what a client's move opens beside the carrying channel, which is untouched. Nothing is left open on a refusal.
 */
internal fun openBesideChannel(
    carrying: DatagramChannel,
    bind: InetSocketAddress,
    pin: SocketPin,
): BesideChannel {
    val fresh =
        try {
            DatagramChannel.open()
        } catch (refused: IOException) {
            return BesideChannel.Refused(Thrown(refused))
        }
    return try {
        fresh.forbidFragmentation()
        fresh.setOption(StandardSocketOptions.SO_RCVBUF, carrying.getOption(StandardSocketOptions.SO_RCVBUF))
        fresh.setOption(StandardSocketOptions.SO_SNDBUF, carrying.getOption(StandardSocketOptions.SO_SNDBUF))
        when (val pinned = pinned(fresh, pin)) {
            is Pinning.Pinned -> Unit
            is Pinning.Refused -> {
                fresh.close()
                return BesideChannel.Refused(pinned.thrown)
            }
            is Pinning.Unpinnable -> {
                fresh.close()
                return BesideChannel.Unpinnable
            }
        }
        fresh.bind(bind)
        val peer = carrying.remoteAddress
        if (peer is InetSocketAddress) fresh.connect(peer)
        fresh.configureBlocking(false)
        val local = fresh.localAddress
        if (local is InetSocketAddress) {
            BesideChannel.Made(fresh, local.toPathKey())
        } else {
            fresh.close()
            BesideChannel.Unsupported
        }
    } catch (refused: IOException) {
        fresh.close()
        BesideChannel.Refused(Thrown(refused))
    }
}
