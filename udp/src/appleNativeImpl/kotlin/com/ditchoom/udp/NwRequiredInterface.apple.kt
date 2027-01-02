@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.udp.nw.nw_udp_create_requiring

@ExperimentalDatagramApi
actual suspend fun UdpSocket.connect(
    to: Dial.HostPort,
    from: BindTo,
    receiveBufferSize: ByteCount,
    bufferFactory: BufferFactory,
    requiredInterface: NwRequiredInterface,
    around: AroundVpn.Allowed,
): OnePeerDatagramChannel = connectRequiring(to, receiveBufferSize, bufferFactory, requiredInterface, NwConnectTrace())

/** The required-interface connect with the caller's [trace], so a test can read the timeline of a connect that succeeded slowly. */
internal suspend fun UdpSocket.connectRequiring(
    to: Dial.HostPort,
    receiveBufferSize: ByteCount,
    bufferFactory: BufferFactory,
    requiredInterface: NwRequiredInterface,
    trace: NwConnectTrace,
): OnePeerDatagramChannel =
    connectNw(to, receiveBufferSize, bufferFactory, trace) {
        nw_udp_create_requiring(to.host.nwText(), to.port.number.toString(), requiredInterface.nwInterfaceType)
    }

private fun Host.nwText(): String =
    when (this) {
        is Host.Name -> lookup
        is Host.Literal -> address.toString()
    }
