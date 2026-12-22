package com.ditchoom.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.io.datagram.DatagramRefusal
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

@OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)
private fun sendRefusalOf(
    e: IOException,
    limit: Int,
    errnos: JdkErrnoTable,
): DatagramRefusal =
    // The errno first, where this host's table can read it (a translated libc's words match no English phrase); the English words after.
    when (errnos.errnoOf(e.message.orEmpty())) {
        UdpErrnos.ENOBUFS -> DatagramRefusal.NotNow.NoBuffers
        UdpErrnos.EAGAIN -> DatagramRefusal.NotNow.WouldBlock
        UdpErrnos.EMSGSIZE ->
            if (limit > 0) DatagramRefusal.PeerRefusal.TooLarge.Over(limit.bytes) else DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown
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
        is DatagramSendError.NotPermitted -> DatagramRefusal.PeerRefusal.NotPermitted
        is DatagramSendError.SourceAddressUnavailable -> DatagramRefusal.Address.Unavailable
        is DatagramSendError.OsError -> DatagramRefusal.LinkRefusal.Broken.Os(error.errno)
        is DatagramSendError.PlatformError, is DatagramSendError.Transport -> DatagramRefusal.LinkRefusal.Broken.Io
    }
