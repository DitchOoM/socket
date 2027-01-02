package com.ditchoom.http.h3

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A class outside the library names [AnyPeerDatagramChannel] as a supertype with no opt-in: this source set opts in to neither `InternalSocketApi` nor
 * `InternalIoApi`. It stays abstract: the receive side ([com.ditchoom.io.datagram.DatagramReceiver.receiveStep] and `inARow`) is
 * `@InternalIoApi`, and overriding either needs that opt-in, so no outside class can be complete yet.
 */
abstract class OutsideChannel : AnyPeerDatagramChannel {
    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: com.ditchoom.transport.datagram.DatagramSendOptions,
    ): DatagramSend = DatagramSend.Sent
}

class OutsideDatagramChannelTest {
    @Test
    fun anOutsideClassMayNameTheInterfaceAsASupertype() {
        assertEquals("OutsideChannel", OutsideChannel::class.simpleName)
    }
}
