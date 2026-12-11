package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.udp.DatagramSendError
import com.ditchoom.udp.jvmSendErrorOf
import java.io.IOException
import java.nio.channels.ClosedChannelException

/**
 * NIO carries no errno: udp's [jvmSendErrorOf] reads the JDK's exception types and strerror phrases once, and
 * this folds its answer into the core's [UdpError]. An unreachable network (an outage) is each datagram's own fault,
 * never the socket's, so an outage cannot count towards the socket's end.
 */
internal fun udpErrorOf(e: IOException): UdpError =
    when (val error = jvmSendErrorOf(e, attempted = 0.bytes, limit = 0.bytes)) {
        is DatagramSendError.PortUnreachable -> UdpError.PortUnreachable
        is DatagramSendError.Unreachable -> UdpError.NetworkUnreachable
        is DatagramSendError.TooLarge -> UdpError.MessageTooLarge
        is DatagramSendError.WouldBlock -> UdpError.NoBufferSpace
        is DatagramSendError.NotPermitted -> UdpError.PermissionDenied
        is DatagramSendError.SourceAddressUnavailable -> UdpError.NetworkUnreachable
        is DatagramSendError.Transport -> if (e is ClosedChannelException) UdpError.SocketClosed else UdpError.Unnamed(Thrown(e))
        is DatagramSendError.OsError, is DatagramSendError.PlatformError -> UdpError.Unnamed(Thrown(e))
    }
