package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import platform.posix.EACCES
import platform.posix.EADDRINUSE
import platform.posix.EADDRNOTAVAIL
import platform.posix.EAFNOSUPPORT
import platform.posix.EAGAIN
import platform.posix.EBADF
import platform.posix.ECONNABORTED
import platform.posix.ECONNREFUSED
import platform.posix.EHOSTDOWN
import platform.posix.EHOSTUNREACH
import platform.posix.EMFILE
import platform.posix.EMSGSIZE
import platform.posix.ENETDOWN
import platform.posix.ENETUNREACH
import platform.posix.ENFILE
import platform.posix.ENOBUFS
import platform.posix.ENOMEM
import platform.posix.ENOPROTOOPT
import platform.posix.ENOTCONN
import platform.posix.ENOTSOCK
import platform.posix.EPERM
import platform.posix.EPIPE
import platform.posix.EPROTO
import platform.posix.ESHUTDOWN
import platform.posix.EWOULDBLOCK

/** Linux's `ENONET` (the peer's host is isolated, by ICMP), which no common header has; Darwin's `EHOSTDOWN` has the same number. */
internal const val HOST_OFF_THE_NETWORK: Int = 64

/** What a POSIX errno said, in the link vocabulary; a number this vocabulary has no leaf for is kept as [DatagramRefusal.LinkRefusal.Broken.Os]. */
@OptIn(InternalIoApi::class)
internal fun posixRefusal(code: Int): DatagramRefusal =
    when (code) {
        ECONNREFUSED -> DatagramRefusal.PeerRefusal.Unreachable.Port
        EHOSTUNREACH, EHOSTDOWN, HOST_OFF_THE_NETWORK -> DatagramRefusal.PeerRefusal.Unreachable.Host
        ENOPROTOOPT -> DatagramRefusal.PeerRefusal.Unreachable.Protocol
        EPROTO -> DatagramRefusal.PeerRefusal.Unreachable.HeaderRefused
        ENETUNREACH, ENETDOWN -> DatagramRefusal.LinkRefusal.NetworkGone
        EMSGSIZE -> DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown
        EACCES, EPERM -> DatagramRefusal.PeerRefusal.NotPermitted
        ENOBUFS -> DatagramRefusal.NotNow.NoBuffers
        EAGAIN, EWOULDBLOCK -> DatagramRefusal.NotNow.WouldBlock
        EMFILE -> DatagramRefusal.Descriptors.Process
        ENFILE -> DatagramRefusal.Descriptors.System
        EBADF, ENOTSOCK -> DatagramRefusal.LinkRefusal.Closed
        // The system took the socket back (iOS does it to a suspended app: a read says ENOTCONN, a send EPIPE; Android says ECONNABORTED): it does not come back.
        ECONNABORTED, ENOTCONN, ESHUTDOWN, EPIPE -> DatagramRefusal.LinkRefusal.Broken.Aborted
        ENOMEM -> DatagramRefusal.LinkRefusal.Broken.OutOfMemory
        EADDRINUSE -> DatagramRefusal.Address.InUse
        EADDRNOTAVAIL -> DatagramRefusal.Address.Unavailable
        EAFNOSUPPORT -> DatagramRefusal.Address.FamilyUnsupported
        else ->
            DatagramRefusal.LinkRefusal.Broken.Os
                .of(code)
    }

/** [posixRefusal] of a read, where "not permitted" is no filter's word on a datagram that leaves but the socket's own (ICMP's is `EACCES`). */
@OptIn(InternalIoApi::class)
internal fun posixReadRefusal(code: Int): DatagramRefusal =
    if (code == EPERM) {
        DatagramRefusal.LinkRefusal.Broken.Os
            .of(code)
    } else {
        posixRefusal(code)
    }
