@file:OptIn(InternalQuicApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.SocketOpenRefused

/**
 * A socket, or what it needs, that could not be opened. An entry point answers each of these as a value ([socketOpenRefusalOf]), so a new way
 * for an open to fail is a leaf here and reaches no caller as an exception.
 */
internal sealed class SocketNotOpened : Exception {
    constructor() : super()

    constructor(cause: Throwable) : super(cause)
}

/**
 * A `qnet` refusal as a throwable: what a socket call that cannot be retried, or a failed open, reports. [reason] is the
 * platform's own reason a refused pin carries, else the refusal itself.
 */
internal class NativeSocketRefusal(
    val refusal: SocketRefusal,
    val reason: SocketRefusal = refusal,
) : SocketNotOpened(),
    SocketOpenRefused {
    override val why: DatagramRefusal
        get() =
            when (refusal) {
                SocketRefusal.EAddrInUse -> DatagramRefusal.Address.InUse
                SocketRefusal.EAddrNotAvail -> DatagramRefusal.Address.Unavailable
                SocketRefusal.EAcces, SocketRefusal.EPerm -> DatagramRefusal.Address.NotPermitted
                SocketRefusal.ENoBufs, SocketRefusal.ENoMem -> DatagramRefusal.LinkRefusal.Broken.OutOfMemory
                else -> DatagramRefusal.LinkRefusal.Broken.Unnamed
            }
    override val message: String get() = if (reason == refusal) refusal.name else "${refusal.name} (${reason.name})"
}

/** The platform's engine refused the socket a link was asked for, for [refusal]. */
internal class LinkSocketRefused(
    val refusal: DatagramRefusal,
) : SocketNotOpened(),
    SocketOpenRefused {
    override val why: DatagramRefusal get() = refusal
    override val message: String get() = refusal.toString()
}

/** The memory a socket's loop, or the connection or server on it, starts with could not be made: [failure] is what its factory threw. */
internal class SocketMemoryFailed(
    failure: Throwable,
) : SocketNotOpened(failure)

/** The platform refused the thread a loop needs, with [thrown]: nothing was opened, and the call may be made again. */
internal class CoreLoopThreadRefused(
    thrown: Throwable,
) : SocketNotOpened(thrown)

/** Whether [this] says that no network, or none with a route, leads to the peer. */
internal fun DatagramRefusal.OpenRefusal.offersNoWay(): Boolean =
    when (this) {
        DatagramRefusal.LinkRefusal.NetworkGone, DatagramRefusal.Pin.NetworkGone, DatagramRefusal.Address.FamilyUnsupported -> true
        else -> false
    }

/** [this] as the refusal an entry point answers, in `qnet`'s words where it has one: a bind reports those as it always has. */
internal fun DatagramRefusal.OpenRefusal.asNotOpened(): SocketNotOpened =
    when (this) {
        DatagramRefusal.Address.InUse -> NativeSocketRefusal(SocketRefusal.EAddrInUse)
        DatagramRefusal.Address.Unavailable -> NativeSocketRefusal(SocketRefusal.EAddrNotAvail)
        DatagramRefusal.Descriptors.Process -> NativeSocketRefusal(SocketRefusal.EMFile)
        DatagramRefusal.Descriptors.System -> NativeSocketRefusal(SocketRefusal.ENFile)
        else -> LinkSocketRefused(this)
    }
