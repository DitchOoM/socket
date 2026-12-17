@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.io.loop.Published
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.StandardSocketOptions
import java.nio.channels.DatagramChannel
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** The channel in use, or the one being replaced while its successor is opened. */
internal sealed interface Held {
    class Live(
        val channel: DatagramChannel,
    ) : Held

    class Replacing(
        val channel: DatagramChannel,
    ) : Held
}

internal fun Held.channel(): DatagramChannel =
    when (this) {
        is Held.Live -> channel
        is Held.Replacing -> channel
    }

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
    val held: Held,
    val ticket: SocketTicket,
    val second: SecondChannel,
)

/**
 * The channel a socket's datagrams go through now, and the second one beside it while a client moves. The loop replaces
 * the carrying one when the network under it changed ([reopen]), opens a second ([openBeside]) and promotes or closes
 * it; any thread sending reads them per send, and a send that met the old channel closed can tell ([replaced]),
 * because the cell no longer holds it as live.
 */
@Published
internal class ChannelCell(
    first: DatagramChannel,
) {
    private val current = AtomicReference(Channels(Held.Live(first), SocketTicket.FIRST, SecondChannel.None))

    fun load(): DatagramChannel = current.load().held.channel()

    /** The channels as one reading, for a send. */
    fun channels(): Channels = current.load()

    /** The second channel, while one is open. */
    fun second(): SecondChannel = current.load().second

    /**
     * Loop thread, with the channel out of its selector: opens a channel in its place, bound to the same local address and
     * port and connected to the same peer, with the same buffer sizes, and closes the old one once the new one holds the
     * address. A fresh socket is what a changed network needs: Android tags a socket with the network it was connected
     * on, and a socket of a network that is gone carries nothing even when the new network hands back the same address.
     * One that cannot be opened leaves the old channel carrying ([Reopened.Kept]): the report that asked for the reopen
     * was a hint, and only the socket's own failure ends the connection.
     */
    fun reopen(): Reopened {
        val was = current.load()
        val old = was.held.channel()
        current.store(Channels(Held.Replacing(old), was.ticket, was.second))
        return when (val fresh = reopenedChannel(old)) {
            is ChannelOpened.Channel -> {
                current.store(Channels(Held.Live(fresh.channel), was.ticket, was.second))
                Reopened.SameEndpoint
            }
            is ChannelOpened.Kept -> {
                current.store(Channels(Held.Live(old), was.ticket, was.second))
                Reopened.Kept(fresh.thrown)
            }
            is ChannelOpened.Refused -> {
                current.store(Channels(Held.Live(old), was.ticket, was.second))
                Reopened.Refused(fresh.thrown)
            }
        }
    }

    /** Loop thread, with the second channel out of the selector: [reopen] for the second channel. */
    fun reopenSecond(): Reopened {
        val was = current.load()
        val second =
            when (val now = was.second) {
                is SecondChannel.Open -> now
                is SecondChannel.Left, is SecondChannel.None -> return Reopened.SameEndpoint
            }
        current.store(Channels(was.held, was.ticket, SecondChannel.None))
        return when (val fresh = reopenedChannel(second.channel)) {
            is ChannelOpened.Channel -> {
                current.store(Channels(was.held, was.ticket, SecondChannel.Open(fresh.channel, second.ticket)))
                Reopened.SameEndpoint
            }
            // A second channel that cannot be reopened is lost, the move it served with it: the connection stays where it is.
            is ChannelOpened.Kept -> {
                second.channel.close()
                Reopened.Refused(fresh.thrown)
            }
            is ChannelOpened.Refused -> Reopened.Refused(fresh.thrown)
        }
    }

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
        val old = was.held.channel()
        val fresh =
            try {
                DatagramChannel.open()
            } catch (refused: IOException) {
                return Beside.Refused(Thrown(refused))
            }
        return try {
            fresh.forbidFragmentation()
            fresh.setOption(StandardSocketOptions.SO_RCVBUF, old.getOption(StandardSocketOptions.SO_RCVBUF))
            fresh.setOption(StandardSocketOptions.SO_SNDBUF, old.getOption(StandardSocketOptions.SO_SNDBUF))
            when (val pinned = pinned(fresh, pin)) {
                is Pinning.Pinned -> Unit
                is Pinning.Refused -> {
                    fresh.close()
                    return Beside.Refused(pinned.thrown)
                }
                is Pinning.Unpinnable -> {
                    fresh.close()
                    return Beside.Unpinnable
                }
            }
            fresh.bind(bind)
            val peer = old.remoteAddress
            if (peer is InetSocketAddress) fresh.connect(peer)
            fresh.configureBlocking(false)
            val local = fresh.localAddress
            if (local is InetSocketAddress) {
                current.store(Channels(was.held, was.ticket, SecondChannel.Open(fresh, ticket)))
                Beside.Opened(local.toPathKey())
            } else {
                // A channel bound to an internet address reports one; one that does not cannot carry the path.
                fresh.close()
                Beside.Unsupported
            }
        } catch (refused: IOException) {
            fresh.close()
            Beside.Refused(Thrown(refused))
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
        current.store(Channels(Held.Live(second.channel), second.ticket, SecondChannel.Left(was.held.channel(), was.ticket)))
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

    /** Whether [used] is being or was replaced since a sender read it: its failure is the swap's, not the socket's. */
    fun replaced(used: DatagramChannel): Boolean =
        when (val held = current.load().held) {
            is Held.Live -> held.channel !== used
            is Held.Replacing -> true
        }
}

/** What opening a channel in an old one's place made. */
internal sealed interface ChannelOpened {
    class Channel(
        val channel: DatagramChannel,
    ) : ChannelOpened

    /** No channel could be opened in its place; the old one is open and as it was. */
    class Kept(
        val thrown: Thrown,
    ) : ChannelOpened

    /** The old channel cannot carry any more (it was closed already or could not be read), and none was opened. */
    class Refused(
        val thrown: Thrown,
    ) : ChannelOpened
}

/**
 * A channel bound to [old]'s local address and port and connected to its peer, with its buffer sizes, opened while [old]
 * is still open ([AddressSharing]: Linux and Android only; elsewhere [old] is closed first, as it always was): both ask
 * the kernel to share the address for the length of the bind, and put it back at once, so no other socket can take the
 * port by sharing it. [old] is closed once the new channel holds the address. A channel that cannot be opened is
 * [ChannelOpened.Kept]: [old] is open and as it was. [old] already closed is [ChannelOpened.Refused].
 */
internal fun reopenedChannel(old: DatagramChannel): ChannelOpened {
    if (!AddressSharing.beside) return reopenedChannelClosingFirst(old)
    val fresh =
        try {
            DatagramChannel.open()
        } catch (refused: IOException) {
            return ChannelOpened.Kept(Thrown(refused))
        }
    return try {
        val local = old.localAddress
        fresh.forbidFragmentation()
        fresh.setOption(StandardSocketOptions.SO_RCVBUF, old.getOption(StandardSocketOptions.SO_RCVBUF))
        fresh.setOption(StandardSocketOptions.SO_SNDBUF, old.getOption(StandardSocketOptions.SO_SNDBUF))
        when (val sharing = AddressSharing.begin(old, fresh)) {
            is AddressSharing.Sharing.Refused -> {
                fresh.close()
                ChannelOpened.Kept(sharing.thrown)
            }
            is AddressSharing.Sharing.On -> boundBeside(old, fresh, local, sharing)
        }
    } catch (refused: IOException) {
        fresh.close()
        if (old.isOpen) ChannelOpened.Kept(Thrown(refused)) else ChannelOpened.Refused(Thrown(refused))
    }
}

/** [fresh] binds [local] beside [old] while both share, connects to [old]'s peer, and replaces [old]; a refusal puts [old] back as it was. */
private fun boundBeside(
    old: DatagramChannel,
    fresh: DatagramChannel,
    local: SocketAddress,
    sharing: AddressSharing.Sharing.On,
): ChannelOpened =
    try {
        val peer = old.remoteAddress
        fresh.bind(local)
        AddressSharing.end(fresh)
        if (peer is InetSocketAddress) fresh.connect(peer)
        fresh.configureBlocking(false)
        old.close()
        ChannelOpened.Channel(fresh)
    } catch (refused: IOException) {
        AddressSharing.restore(old, sharing.oldWas)
        fresh.close()
        ChannelOpened.Kept(Thrown(refused))
    }

/** [reopenedChannel] for a kernel that cannot hold both: [old] is closed first, and one that cannot be replaced is [ChannelOpened.Refused]. */
private fun reopenedChannelClosingFirst(old: DatagramChannel): ChannelOpened {
    val fresh =
        try {
            DatagramChannel.open()
        } catch (refused: IOException) {
            old.close()
            return ChannelOpened.Refused(Thrown(refused))
        }
    return try {
        val local = old.localAddress
        val peer = old.remoteAddress
        val receive = old.getOption(StandardSocketOptions.SO_RCVBUF)
        val send = old.getOption(StandardSocketOptions.SO_SNDBUF)
        old.close()
        fresh.forbidFragmentation()
        fresh.setOption(StandardSocketOptions.SO_RCVBUF, receive)
        fresh.setOption(StandardSocketOptions.SO_SNDBUF, send)
        fresh.bind(local)
        if (peer is InetSocketAddress) fresh.connect(peer)
        fresh.configureBlocking(false)
        ChannelOpened.Channel(fresh)
    } catch (refused: IOException) {
        fresh.close()
        old.close()
        ChannelOpened.Refused(Thrown(refused))
    }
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
