@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.AnyPeerDatagramChannel
import com.ditchoom.udp.DatagramCapabilities
import com.ditchoom.udp.DatagramSendError
import com.ditchoom.udp.DatagramSendException
import com.ditchoom.udp.DatagramSendOptions
import com.ditchoom.udp.InternalDatagramLoopApi
import kotlinx.coroutines.awaitCancellation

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
    override val maxWritableSize: ByteCount get() = inner.maxWritableSize

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = inner.receiveStep(handler)

    override suspend fun send(
        payload: ReadBuffer,
        to: SocketAddress,
        options: DatagramSendOptions,
    ) {
        when (val decided = fault(++sends, to)) {
            is SendFault.Passes -> inner.send(payload, to, options)
            is SendFault.Refuses -> throw DatagramSendException(decided.error)
            is SendFault.Hangs -> awaitCancellation()
        }
    }

    override fun close() = inner.close()
}
