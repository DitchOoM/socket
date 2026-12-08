package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.SocketRefusal

/** Whose kernel a stack's sockets run on, where it decides how a server's sockets are best laid out. */
internal enum class Kernel { Darwin, Linux }

/** What a socket's kernel lets a wildcard listener open beside itself, as `qn_udp_capabilities` reports it. */
internal sealed interface KernelSiblings {
    data object None : KernelSiblings

    /** A socket bound to one address of the port takes that address's datagrams: the most specific socket wins. */
    class ByAddress(
        val kernel: Kernel,
    ) : KernelSiblings
}

/** What a server's stack offers beside its listener, read once as the listener opens. */
internal sealed interface Siblings {
    /** Nothing: the JDK stack, Network.framework, a lent channel. */
    data object None : Siblings

    /** A more specific socket on the port takes its datagrams; at most [budget] descriptors may be spent on them. */
    class BySpecificity(
        val kernel: Kernel,
        val budget: Int,
    ) : Siblings
}

/** What opening a sibling did. */
internal sealed interface SiblingOpened {
    /** Descriptor [fd], bound to [bound] (its address and the listener's port). */
    class Opened(
        val fd: Int,
        val bound: PathKey,
    ) : SiblingOpened

    class Refused(
        val refusal: SocketRefusal,
    ) : SiblingOpened
}

/**
 * A socket a listener opened beside itself, as a receive reads it: its [cell] and the address it is bound to, which
 * every datagram read on it [arrived] at (the socket asks for no PKTINFO: its address is its own).
 */
internal class Sibling(
    val ticket: SocketTicket,
    val cell: DescriptorCell,
    val arrived: ArrivedOn.At,
) : ReceiveOn
