@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal

/**
 * What a qnet call said went wrong, once, in the link vocabulary: [code] is a (positive) `QN_E*` code. [limit] is the most a
 * datagram carries here, for a refusal as too large (zero where the link does not know it). A code qnet itself has no number for
 * (it answers `QN_OTHER`) is [DatagramRefusal.LinkRefusal.Broken.Os] with no number (`-1`), so nothing is guessed.
 */
internal fun refusalOfQnet(
    code: Int,
    limit: Int,
): DatagramRefusal =
    when (code) {
        Qn.EAGAIN -> DatagramRefusal.NotNow.WouldBlock
        Qn.EMSGSIZE ->
            if (limit > 0) {
                DatagramRefusal.PeerRefusal.TooLarge.Over(limit.bytes)
            } else {
                DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown
            }
        Qn.ENETUNREACH -> DatagramRefusal.LinkRefusal.NetworkGone
        Qn.EHOSTUNREACH -> DatagramRefusal.PeerRefusal.Unreachable.Host
        Qn.ECONNREFUSED -> DatagramRefusal.PeerRefusal.Unreachable.Port
        Qn.ENOBUFS -> DatagramRefusal.NotNow.NoBuffers
        Qn.EACCES, Qn.EPERM -> DatagramRefusal.PeerRefusal.NotPermitted
        Qn.EBADF, Qn.EPIPE -> DatagramRefusal.LinkRefusal.Closed
        Qn.EIO -> DatagramRefusal.LinkRefusal.Broken.Io
        Qn.EADDRINUSE -> DatagramRefusal.Address.InUse
        Qn.EADDRNOTAVAIL -> DatagramRefusal.Address.Unavailable
        Qn.EAFNOSUPPORT -> DatagramRefusal.Address.FamilyUnsupported
        Qn.ENOMEM -> DatagramRefusal.LinkRefusal.Broken.OutOfMemory
        Qn.EINVAL -> DatagramRefusal.LinkRefusal.Broken.Invalid
        Qn.ENOPROTOOPT, Qn.ENOSYS -> DatagramRefusal.LinkRefusal.Broken.Unsupported
        Qn.EMFILE -> DatagramRefusal.Descriptors.Process
        Qn.ENFILE -> DatagramRefusal.Descriptors.System
        Qn.EUNPINNABLE -> DatagramRefusal.Pin.Unpinnable
        Qn.ENODEV -> DatagramRefusal.PeerRefusal.Unreachable.Interface
        else -> DatagramRefusal.LinkRefusal.Broken.Os(-1)
    }

/** The refusal of a negated `QN_E*` result of opening a socket: a refused pin carries the platform's own reason above `QN_CAUSE_SHIFT`. */
internal fun refusalOfOpen(negated: Int): DatagramRefusal {
    val code = -negated
    if (code and 0xff == Qn.EPINREFUSED) {
        return DatagramRefusal.Pin.Refused(refusalOfQnet(code shr Qn.CAUSE_SHIFT, 0))
    }
    return refusalOfQnet(code, 0)
}

/** The refusal of a group join or leave: the same codes as anywhere, which mean something of their own there. */
internal fun refusalOfGroup(code: Int): DatagramRefusal.OpenRefusal =
    when (code) {
        Qn.ENODEV -> DatagramRefusal.Group.NoSuchInterface
        Qn.EADDRINUSE -> DatagramRefusal.Group.AlreadyJoined
        Qn.EADDRNOTAVAIL -> DatagramRefusal.Group.NotJoined
        Qn.EINVAL, Qn.EAFNOSUPPORT -> DatagramRefusal.Group.NotAGroup
        Qn.ENOBUFS, Qn.ENOMEM -> DatagramRefusal.Group.TooMany
        Qn.EPERM, Qn.EACCES -> DatagramRefusal.Group.NotPermitted
        // No interface was named and no route says which one the group is on.
        Qn.ENETUNREACH, Qn.EHOSTUNREACH -> DatagramRefusal.Group.NoSuchInterface
        else -> refusalOfQnet(code, 0).forOpen()
    }
