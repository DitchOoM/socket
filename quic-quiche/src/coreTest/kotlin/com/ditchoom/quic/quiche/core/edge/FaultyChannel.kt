@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.AnyPeerDatagramChannel
import com.ditchoom.udp.DatagramCapabilities
import com.ditchoom.udp.DatagramSendError
import com.ditchoom.udp.DatagramSendException
import com.ditchoom.udp.DatagramSendOptions
import com.ditchoom.udp.InternalDatagramLoopApi

/** What a [FaultyChannel] does with one send. */
internal sealed interface SendFault {
    data object Passes : SendFault

    /** The send throws as udp does for this [error]: the channel stays open. */
    class Refuses(
        val error: DatagramSendError,
    ) : SendFault

    /** The send never returns, until cancelled. */
    data object Hangs : SendFault
}

/** [inner], whose sends [fault] decides one by one (counted from 1, with each destination); receives pass through. */
internal class FaultyChannel(
    private val inner: AnyPeerDatagramChannel,
    private val fault: (n: Int, to: SocketAddress) -> SendFault,
) : AnyPeerDatagramChannel {
    private var sends = 0
    override val localAddress: SocketAddress get() = inner.localAddress
    override val isOpen: Boolean get() = inner.isOpen
    override val capabilities: DatagramCapabilities get() = inner.capabilities
    override val maxPayload: ByteCount get() = inner.maxPayload
    override val delivery: DatagramDelivery get() = inner.delivery

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = inner.receiveStep(handler)

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend =
        when (val decided = fault(++sends, to)) {
            is SendFault.Passes -> inner.send(to, payload, options)
            is SendFault.Refuses -> refused(decided.error)
            // A send never waits, so a send that cannot go is a full room.
            is SendFault.Hangs -> DatagramSend.Dropped.Full
        }

    /** What udp answers for this error: the four it names are drops, the rest throw. */
    private fun refused(error: DatagramSendError): DatagramSend =
        when (error) {
            is DatagramSendError.TooLarge -> DatagramSend.Dropped.TooBig
            is DatagramSendError.WouldBlock -> DatagramSend.Dropped.Full
            is DatagramSendError.Unreachable, DatagramSendError.PortUnreachable -> DatagramSend.Dropped.PathGone
            else -> throw DatagramSendException(error)
        }

    override fun close() = inner.close()
}
