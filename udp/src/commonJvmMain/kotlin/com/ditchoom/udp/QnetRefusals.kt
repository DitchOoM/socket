@file:OptIn(InternalIoApi::class, InternalQnetApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetCodes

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
        QnetCodes.QN_EAGAIN -> DatagramRefusal.NotNow.WouldBlock
        QnetCodes.QN_EMSGSIZE ->
            if (limit >
                0
            ) {
                DatagramRefusal.PeerRefusal.TooLarge.Over(limit.bytes)
            } else {
                DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown
            }
        QnetCodes.QN_ENETUNREACH -> DatagramRefusal.LinkRefusal.NetworkGone
        QnetCodes.QN_EHOSTUNREACH -> DatagramRefusal.PeerRefusal.Unreachable.Host
        QnetCodes.QN_ECONNREFUSED -> DatagramRefusal.PeerRefusal.Unreachable.Port
        QnetCodes.QN_ENOBUFS -> DatagramRefusal.NotNow.NoBuffers
        QnetCodes.QN_EACCES, QnetCodes.QN_EPERM -> DatagramRefusal.PeerRefusal.NotPermitted
        QnetCodes.QN_EBADF, QnetCodes.QN_EPIPE -> DatagramRefusal.LinkRefusal.Closed
        QnetCodes.QN_EIO -> DatagramRefusal.LinkRefusal.Broken.Io
        QnetCodes.QN_EADDRINUSE -> DatagramRefusal.Address.InUse
        QnetCodes.QN_EADDRNOTAVAIL -> DatagramRefusal.Address.Unavailable
        QnetCodes.QN_EAFNOSUPPORT -> DatagramRefusal.Address.FamilyUnsupported
        QnetCodes.QN_ENOMEM -> DatagramRefusal.LinkRefusal.Broken.OutOfMemory
        QnetCodes.QN_EINVAL -> DatagramRefusal.LinkRefusal.Broken.Invalid
        QnetCodes.QN_ENOPROTOOPT, QnetCodes.QN_ENOSYS -> DatagramRefusal.LinkRefusal.Broken.Unsupported
        QnetCodes.QN_EMFILE -> DatagramRefusal.Descriptors.Process
        QnetCodes.QN_ENFILE -> DatagramRefusal.Descriptors.System
        QnetCodes.QN_EUNPINNABLE -> DatagramRefusal.Pin.Unpinnable
        else -> DatagramRefusal.LinkRefusal.Broken.Os(-1)
    }

/** The refusal of a negated `QN_E*` result of opening a socket: a refused pin carries the platform's own reason above `QN_CAUSE_SHIFT`. */
internal fun refusalOfOpen(negated: Int): DatagramRefusal {
    val code = -negated
    if (code and 0xff == QnetCodes.QN_EPINREFUSED) {
        return DatagramRefusal.Pin.Refused(refusalOfQnet(code shr QnetCodes.QN_CAUSE_SHIFT, 0))
    }
    return refusalOfQnet(code, 0)
}
