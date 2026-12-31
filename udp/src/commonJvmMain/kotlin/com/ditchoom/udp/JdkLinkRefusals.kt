package com.ditchoom.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramSendError
import java.io.IOException
import java.net.BindException
import java.nio.channels.ClosedChannelException

/**
 * The refusal a JDK channel's exception says, in the link vocabulary. The send classifier ([jvmSendErrorOf]) reads the
 * exception types and the system's error phrases once; this folds its answer into the one set every engine reports.
 * [limit] is the most a datagram carries, for a refusal as too large (zero where the link does not know it).
 */
@OptIn(InternalIoApi::class)
internal fun refusalOf(
    e: IOException,
    limit: Int,
    errnos: JdkErrnoTable = HostErrnoTable.current,
): DatagramRefusal =
    when (e) {
        is ClosedChannelException -> DatagramRefusal.LinkRefusal.Closed
        is BindException ->
            when {
                e.message?.contains("in use") == true -> DatagramRefusal.Address.InUse
                e.message?.contains("assign requested address") == true -> DatagramRefusal.Address.Unavailable
                else -> sendRefusalOf(e, limit, errnos)
            }
        else -> sendRefusalOf(e, limit, errnos)
    }

/**
 * [refusalOf] an exception a read threw. "Operation not permitted" is no filter's word on a datagram that leaves there but the socket's
 * own: an ICMP answer reads as "Permission denied".
 */
@OptIn(InternalIoApi::class)
internal fun readRefusalOf(
    e: IOException,
    errnos: JdkErrnoTable = HostErrnoTable.current,
): DatagramRefusal =
    if (udpErrnoOf(e, errnos) == UdpErrnos.EPERM) {
        DatagramRefusal.LinkRefusal.Broken.Os
            .of(UdpErrnos.EPERM)
    } else {
        refusalOf(e, 0, errnos)
    }

/**
 * The errno behind [e]'s words, in Linux's numbers ([UdpErrnos]): this host's own libc table first (a translated libc's words match no
 * English phrase), then the English words, which are the same on Darwin, glibc and bionic.
 */
@OptIn(InternalIoApi::class)
private fun udpErrnoOf(
    e: IOException,
    errnos: JdkErrnoTable,
): Int {
    val message = e.message.orEmpty()
    val told = errnos.errnoOf(message)
    if (told != JdkErrnoTable.NO_ERRNO) return told
    return UdpErrnos.ENGLISH.entries
        .firstOrNull { message.contains(it.key) }
        ?.value ?: JdkErrnoTable.NO_ERRNO
}

@OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)
private fun sendRefusalOf(
    e: IOException,
    limit: Int,
    errnos: JdkErrnoTable,
): DatagramRefusal =
    when (udpErrnoOf(e, errnos)) {
        UdpErrnos.ENOBUFS -> DatagramRefusal.NotNow.NoBuffers
        UdpErrnos.EAGAIN -> DatagramRefusal.NotNow.WouldBlock
        UdpErrnos.EMSGSIZE ->
            if (limit > 0) DatagramRefusal.PeerRefusal.TooLarge.Over(limit.bytes) else DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown
        UdpErrnos.ECONNREFUSED -> DatagramRefusal.PeerRefusal.Unreachable.Port
        UdpErrnos.ENETDOWN, UdpErrnos.ENETUNREACH, UdpErrnos.ENETRESET -> DatagramRefusal.LinkRefusal.NetworkGone
        UdpErrnos.EHOSTDOWN, UdpErrnos.EHOSTUNREACH, UdpErrnos.ENONET -> DatagramRefusal.PeerRefusal.Unreachable.Host
        UdpErrnos.ENOPROTOOPT -> DatagramRefusal.PeerRefusal.Unreachable.Protocol
        UdpErrnos.EPROTO -> DatagramRefusal.PeerRefusal.Unreachable.HeaderRefused
        UdpErrnos.EACCES, UdpErrnos.EPERM -> DatagramRefusal.PeerRefusal.NotPermitted
        UdpErrnos.EBADF -> DatagramRefusal.LinkRefusal.Closed
        UdpErrnos.ECONNABORTED, UdpErrnos.ENOTCONN, UdpErrnos.ESHUTDOWN, UdpErrnos.EPIPE -> DatagramRefusal.LinkRefusal.Broken.Aborted
        UdpErrnos.EINVAL -> DatagramRefusal.LinkRefusal.Broken.Invalid
        UdpErrnos.EADDRNOTAVAIL -> DatagramRefusal.Address.Unavailable
        else -> sendRefusalByPhrase(e, limit)
    }

@OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)
private fun sendRefusalByPhrase(
    e: IOException,
    limit: Int,
): DatagramRefusal =
    when (val error = jvmSendErrorOf(e, attempted = 0.bytes, limit = limit.bytes)) {
        is DatagramSendError.PortUnreachable -> DatagramRefusal.PeerRefusal.Unreachable.Port
        is DatagramSendError.Unreachable -> DatagramRefusal.PeerRefusal.Unreachable.Host
        is DatagramSendError.TooLarge ->
            if (limit >
                0
            ) {
                DatagramRefusal.PeerRefusal.TooLarge.Over(limit.bytes)
            } else {
                DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown
            }
        // ENOBUFS (an interface queue with no room) and EAGAIN (a socket with none) are one send error and two refusals: they wait differently.
        is DatagramSendError.WouldBlock ->
            if (e.message?.contains("No buffer space available") ==
                true
            ) {
                DatagramRefusal.NotNow.NoBuffers
            } else {
                DatagramRefusal.NotNow.WouldBlock
            }
        is DatagramSendError.BroadcastRefused, is DatagramSendError.NotPermitted -> DatagramRefusal.PeerRefusal.NotPermitted
        is DatagramSendError.SourceAddressUnavailable -> DatagramRefusal.Address.Unavailable
        is DatagramSendError.OsError ->
            DatagramRefusal.LinkRefusal.Broken.Os
                .of(error.errno)
        is DatagramSendError.PlatformError, is DatagramSendError.Transport -> DatagramRefusal.LinkRefusal.Broken.Unnamed
    }
