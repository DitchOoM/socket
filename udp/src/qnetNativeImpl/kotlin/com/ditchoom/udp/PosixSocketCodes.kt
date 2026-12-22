@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.udp.qnet.QN_CAUSE_SHIFT
import com.ditchoom.udp.qnet.QN_EACCES
import com.ditchoom.udp.qnet.QN_EADDRINUSE
import com.ditchoom.udp.qnet.QN_EADDRNOTAVAIL
import com.ditchoom.udp.qnet.QN_EAFNOSUPPORT
import com.ditchoom.udp.qnet.QN_EAGAIN
import com.ditchoom.udp.qnet.QN_EBADF
import com.ditchoom.udp.qnet.QN_ECONNREFUSED
import com.ditchoom.udp.qnet.QN_EHOSTUNREACH
import com.ditchoom.udp.qnet.QN_EINVAL
import com.ditchoom.udp.qnet.QN_EIO
import com.ditchoom.udp.qnet.QN_EMFILE
import com.ditchoom.udp.qnet.QN_EMSGSIZE
import com.ditchoom.udp.qnet.QN_ENETUNREACH
import com.ditchoom.udp.qnet.QN_ENFILE
import com.ditchoom.udp.qnet.QN_ENOBUFS
import com.ditchoom.udp.qnet.QN_ENOMEM
import com.ditchoom.udp.qnet.QN_ENOPROTOOPT
import com.ditchoom.udp.qnet.QN_ENOSYS
import com.ditchoom.udp.qnet.QN_EPERM
import com.ditchoom.udp.qnet.QN_EPINREFUSED
import com.ditchoom.udp.qnet.QN_EPIPE
import com.ditchoom.udp.qnet.QN_EUNPINNABLE

/**
 * What a qnet call said went wrong, once, in the link vocabulary: [code] is a (positive) `QN_E*` code. [limit] is the most a
 * datagram carries here, for a refusal as too large (zero where the link does not know it). A code qnet itself has no number for
 * (it answers `QN_OTHER`) is [DatagramRefusal.LinkRefusal.Broken.Os] with no number (`-1`), so nothing is guessed.
 */
@OptIn(InternalIoApi::class)
internal fun refusalOfQnet(
    code: Int,
    limit: Int,
): DatagramRefusal =
    when (code) {
        QN_EAGAIN -> DatagramRefusal.NotNow.WouldBlock
        QN_EMSGSIZE ->
            if (limit >
                0
            ) {
                DatagramRefusal.PeerRefusal.TooLarge.Over(limit.bytes)
            } else {
                DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown
            }
        QN_ENETUNREACH -> DatagramRefusal.LinkRefusal.NetworkGone
        QN_EHOSTUNREACH -> DatagramRefusal.PeerRefusal.Unreachable.Host
        QN_ECONNREFUSED -> DatagramRefusal.PeerRefusal.Unreachable.Port
        QN_ENOBUFS -> DatagramRefusal.NotNow.NoBuffers
        QN_EACCES, QN_EPERM -> DatagramRefusal.PeerRefusal.NotPermitted
        QN_EBADF, QN_EPIPE -> DatagramRefusal.LinkRefusal.Closed
        QN_EIO -> DatagramRefusal.LinkRefusal.Broken.Io
        QN_EADDRINUSE -> DatagramRefusal.Address.InUse
        QN_EADDRNOTAVAIL -> DatagramRefusal.Address.Unavailable
        QN_EAFNOSUPPORT -> DatagramRefusal.Address.FamilyUnsupported
        QN_ENOMEM -> DatagramRefusal.LinkRefusal.Broken.OutOfMemory
        QN_EINVAL -> DatagramRefusal.LinkRefusal.Broken.Invalid
        QN_ENOPROTOOPT, QN_ENOSYS -> DatagramRefusal.LinkRefusal.Broken.Unsupported
        QN_EMFILE -> DatagramRefusal.Descriptors.Process
        QN_ENFILE -> DatagramRefusal.Descriptors.System
        QN_EUNPINNABLE -> DatagramRefusal.Pin.Unpinnable
        else -> DatagramRefusal.LinkRefusal.Broken.Os(-1)
    }

/** The refusal of a negated `QN_E*` result of opening a socket: a refused pin carries the platform's own reason above [QN_CAUSE_SHIFT]. */
@OptIn(InternalIoApi::class)
internal fun refusalOfOpen(negated: Int): DatagramRefusal {
    val code = -negated
    if (code and 0xff == QN_EPINREFUSED) return DatagramRefusal.Pin.Refused(refusalOfQnet(code shr QN_CAUSE_SHIFT, 0))
    return refusalOfQnet(code, 0)
}

/** Whether the refusal of one datagram is about its peer only, so the records after it still go: the leaves marked [DatagramRefusal.PeerRefusal]. */
@OptIn(InternalIoApi::class)
internal fun isPerPeer(refusal: DatagramRefusal): Boolean = refusal is DatagramRefusal.PeerRefusal
