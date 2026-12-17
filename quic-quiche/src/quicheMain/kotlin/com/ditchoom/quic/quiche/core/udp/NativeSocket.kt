@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.nativeRefusalOf
import com.ditchoom.quic.tuning.UdpBatching
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** How a socket's reads reach the loop: one datagram per message, or split from coalesced messages. */
internal sealed interface Receiving {
    data object PerDatagram : Receiving

    /** `UDP_GRO` is on: each read is one `recvmmsg`, split into datagrams per message. */
    data object Coalesced : Receiving
}

/**
 * A UDP socket `qnet` opened: non-blocking, close-on-exec, its buffers asked of the kernel and read back, bound and,
 * for a client, connected. [spec] is the native block the socket was opened from, and holds the carrying socket's local
 * address and network between calls; [reopen] opens it again from the same block on the same local address, port and
 * network. A client's move opens a second descriptor beside it ([openBeside]), which [promote] makes the carrying one,
 * leaving the old one read only, or [closeSecond] closes, as it closes a left one: never more than two. Its batching
 * is probed once, at open ([SocketOpening]), and [gro] says how `UDP_GRO` went the last time a descriptor was opened.
 */
@Published
internal class NativeSocket internal constructor(
    private val shim: NetShim,
    private val spec: NativeBytes,
    first: Int,
    firstOptions: AppliedOptions,
    private val request: GroRequest,
    val capability: BatchCapability,
    val receiving: Receiving,
    /** What the kernel lets this socket, as a wildcard listener, open beside itself. */
    val siblings: KernelSiblings = KernelSiblings.None,
) {
    private val options = OptionsCell(firstOptions)

    /** What the socket's last open did about `UDP_GRO`. */
    val gro: GroSetup get() = options.load().gro

    /** Whether this socket's datagrams carry DF, as it was set at its last open. */
    val dontFragment: DontFragment get() = options.load().dontFragment

    private val pair = AtomicReference<NativePair>(NativePair.One(SocketTicket.FIRST, spec.intAt(SpecLayout.BIND), DescriptorCell(first)))

    /** The carrying socket's descriptor and the senders using it. */
    val cell: DescriptorCell get() = pair.load().cell()

    val local: PathKey get() = recordAt(spec, SpecLayout.LOCAL)

    val grantedReceive: Int get() = spec.intAt(SpecLayout.GRANTED_RCV)

    val grantedSend: Int get() = spec.intAt(SpecLayout.GRANTED_SND)

    /**
     * Loop thread: opens a socket on the address and port this one holds, to the same peer, while this one is still open
     * (`QN_SPEC_ALONGSIDE`: the kernel lets both bind for the length of the bind), and closes this one once the new one
     * holds the address. A new socket that cannot be opened leaves this one carrying, unchanged: [Reopened.Kept]. A cell
     * that was closed already is [Reopened.Refused].
     *
     * Darwin is the exception, and keeps the order of closing first: XNU refuses the second connect to the 4-tuple the old
     * socket holds (EADDRINUSE, checked on macOS), so no order binds the new socket beside it. A Darwin socket is not tagged
     * to a network the way Android's is, and its reopen that cannot be made ends the connection there ([Reopened.Refused]).
     */
    fun reopen(): Reopened {
        copyRecord(spec, SpecLayout.LOCAL, SpecLayout.BIND)
        var answer: Reopened = Reopened.SameEndpoint
        val beside = !(siblings is KernelSiblings.ByAddress && siblings.kernel == Kernel.Darwin)
        val replaced =
            cell.replace { old ->
                if (beside) spec.putInt(SpecLayout.ALONGSIDE, old + 1) else shim.close(old)
                val fd = shim.udpOpenSocket(spec.address)
                spec.putInt(SpecLayout.ALONGSIDE, 0)
                if (fd >= 0) {
                    if (beside) shim.close(old)
                    options.store(applyOptions(shim, fd, spec.intAt(SpecLayout.BIND), request))
                    Swapped.To(fd)
                } else if (beside) {
                    answer = Reopened.Kept(Thrown(NativeSocketRefusal(SocketRefusal.of(-fd))))
                    Swapped.Kept
                } else {
                    answer = Reopened.Refused(Thrown(NativeSocketRefusal(SocketRefusal.of(-fd))))
                    Swapped.Gone
                }
            }
        return when (replaced) {
            Quiesced.Quiet -> answer
            // Closed already: nothing was closed or opened, and the number it held is not this socket's any more.
            Quiesced.WasClosed -> Reopened.Refused(Thrown(NativeSocketRefusal(SocketRefusal.EBadF)))
        }
    }

    /**
     * Loop thread: opens a socket on [bind]'s address and a port of its own, on [network], to the same peer, beside this
     * one, and names it [ticket]; a second one still open is closed first. The carrying descriptor and the local address
     * and network this socket reports are unchanged until [promote]. A pin `qnet` cannot make is [Beside.Unpinnable], one
     * the platform refused [Beside.Refused]; neither leaves a descriptor open.
     */
    fun openBeside(
        bind: PathKey,
        ticket: SocketTicket,
        network: NativeNetwork,
    ): Beside {
        closeSecond()
        val carrying = pair.load()
        val carryingLocal = local
        val carryingNetwork = spec.longAt(SpecLayout.NET)
        putRecord(spec, SpecLayout.BIND, PathKey(bind.family, 0, bind.hi, bind.lo))
        putNetwork(spec, network)
        val fd = shim.udpOpenSocket(spec.address)
        spec.putLong(SpecLayout.NET, carryingNetwork)
        if (fd < 0) {
            putRecord(spec, SpecLayout.LOCAL, carryingLocal)
            val refused = nativeRefusalOf(-fd)
            return if (refused.refusal == SocketRefusal.EUnpinnable) Beside.Unpinnable else Beside.Refused(Thrown(refused))
        }
        val family = spec.intAt(SpecLayout.BIND)
        val applied = applyOptions(shim, fd, family, request)
        val second = SecondDescriptor(ticket, DescriptorCell(fd), recordAt(spec, SpecLayout.LOCAL), family, applied, network)
        putRecord(spec, SpecLayout.LOCAL, carryingLocal)
        pair.store(NativePair.Two(carrying.carrying(), carrying.family(), carrying.cell(), second))
        return Beside.Opened(second.local)
    }

    /**
     * Loop thread, a wildcard listener's: opens a socket bound to [address] on this socket's port, beside it, which takes
     * that address's datagrams from it (`QN_SHARE_ADDRESS`), with the options this one has. The spec block is left as
     * it was, so [reopen] still opens this socket.
     */
    fun openSibling(address: PathKey): SiblingOpened {
        val listener = local
        val granted = grantedReceive
        val grantedSend = grantedSend
        putRecord(spec, SpecLayout.BIND, PathKey(address.family, listener.port, address.hi, address.lo))
        spec.putInt(SpecLayout.SHARE, PortShare.Address.code)
        val fd = shim.udpOpenSocket(spec.address)
        spec.putInt(SpecLayout.SHARE, PortShare.Alone.code)
        val bound = recordAt(spec, SpecLayout.LOCAL)
        putRecord(spec, SpecLayout.BIND, listener)
        putRecord(spec, SpecLayout.LOCAL, listener)
        spec.putInt(SpecLayout.GRANTED_RCV, granted)
        spec.putInt(SpecLayout.GRANTED_SND, grantedSend)
        if (fd < 0) return SiblingOpened.Refused(SocketRefusal.of(-fd))
        applyOptions(shim, fd, address.family, GroRequest.Declined)
        return SiblingOpened.Opened(fd, bound)
    }

    /**
     * Loop thread: the second descriptor carries from now on, its cell and ticket published in one store, and the old
     * one is left: read through a cell of its own until [closeSecond]. Its old cell is shut, the descriptor kept open,
     * once no sender is inside a call on it: a sender that read the old pairing finds it closed, a replacement, which
     * drops its datagrams ([NativeSend]), so nothing is sent from the left descriptor.
     */
    fun promote() {
        val two =
            when (val now = pair.load()) {
                is NativePair.Two -> now
                is NativePair.One, is NativePair.Draining -> return
            }
        val second = two.second
        val shared = DescriptorCell(two.cell.descriptor())
        val left = SecondDescriptor(two.carrying, shared, local, two.family, options.load(), networkAt(spec))
        putRecord(spec, SpecLayout.LOCAL, second.local)
        putNetwork(spec, second.network)
        options.store(second.options)
        pair.store(NativePair.Draining(second.ticket, second.family, second.cell, left))
        two.cell.close { }
    }

    /** Loop thread: [reopen] for the second descriptor, on its own address and port; one that cannot be is closed. */
    fun reopenSecond(): Reopened {
        val two =
            when (val now = pair.load()) {
                is NativePair.Two -> now
                is NativePair.One, is NativePair.Draining -> return Reopened.SameEndpoint
            }
        val old = two.second
        val carryingLocal = local
        old.cell.close { fd -> shim.close(fd) }
        val carryingNetwork = spec.longAt(SpecLayout.NET)
        putRecord(spec, SpecLayout.BIND, old.local)
        putNetwork(spec, old.network)
        val fd = shim.udpOpenSocket(spec.address)
        spec.putLong(SpecLayout.NET, carryingNetwork)
        putRecord(spec, SpecLayout.LOCAL, carryingLocal)
        if (fd < 0) {
            pair.store(NativePair.One(two.carrying, two.family, two.cell))
            return Reopened.Refused(Thrown(NativeSocketRefusal(SocketRefusal.of(-fd))))
        }
        val applied = applyOptions(shim, fd, old.family, request)
        pair.store(
            NativePair.Two(
                two.carrying,
                two.family,
                two.cell,
                SecondDescriptor(old.ticket, DescriptorCell(fd), old.local, old.family, applied, old.network),
            ),
        )
        return Reopened.SameEndpoint
    }

    /** Loop thread: closes the second descriptor, open or left, once no sender is inside a call on it. */
    fun closeSecond() {
        val now = pair.load()
        val second =
            when (now) {
                is NativePair.Two -> now.second
                is NativePair.Draining -> now.left
                is NativePair.One -> return
            }
        pair.store(NativePair.One(now.carrying(), now.family(), now.cell()))
        second.cell.close { fd -> shim.close(fd) }
    }

    /** Any thread: the carrying socket's ticket and family, and the second descriptor while one is open or left. */
    fun pair(): NativePair = pair.load()

    /** The second descriptor, for the poller, once one is open or left; the carrying one otherwise. */
    fun secondDescriptor(): Int =
        when (val now = pair.load()) {
            is NativePair.Two -> now.second.cell.descriptor()
            is NativePair.Draining -> now.left.cell.descriptor()
            is NativePair.One -> now.cell.descriptor()
        }

    companion object {
        /** The spec block's size in bytes, as `qnet.h` lays it out. */
        const val SPEC_BYTES = SpecLayout.BYTES

        /**
         * The most datagrams one coalesced read holds: a socket asks for `UDP_GRO` only when its batch can take them
         * all.
         */
        const val GRO_MAX_DATAGRAMS = 64

        fun open(
            shim: NetShim,
            spec: NativeBytes,
            bind: PathKey,
            peer: SocketPeer,
            receiveBytes: Int,
            sendBytes: Int,
            ceiling: UdpBatching,
            maxDatagrams: Int,
            gro: GroRequest = GroRequest.Declined,
            network: NativeNetwork = NativeNetwork.Default,
        ): NativeOpened = SocketOpening.open(shim, spec, bind, peer, receiveBytes, sendBytes, ceiling, maxDatagrams, gro, network)

        /** The newest batching both the kernel and [batching] allow, chosen once per socket. */
        fun capabilityOf(
            caps: Int,
            segments: Int,
            batching: UdpBatching,
            maxDatagrams: Int,
            gro: Gro = Gro.Off,
        ): BatchCapability = SocketOpening.capabilityOf(caps, segments, batching, maxDatagrams, gro)
    }
}
