@file:MustUseReturnValues

package com.ditchoom.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi

/**
 * A **connected** UDP socket (`connect()`ed to one peer): the one-peer [Datagrams]. What [UdpSocket.connect] returns.
 *
 * Receiving, delivery facts, close and the never-waiting `send(payload)` are [Datagrams.OnePeer]'s. What UDP adds is the
 * control plane: [send] with [DatagramSendOptions] (ECN, DiffServ, don't-fragment, hop limit, source address), and [capabilities],
 * which says which of those this platform honours. A send reads its payload without consuming it, so one buffer can be sent
 * again with no `resetForRead()` between; the buffer is borrowed and the channel keeps nothing of it after the call.
 *
 * Only a connected socket learns of an ICMP "port unreachable": the kernel attributes it by the 4-tuple. It surfaces as
 * [com.ditchoom.io.datagram.DatagramDrop.PathGone] on the send after it arrived.
 *
 * [localAddress] is the typed maybe-known [LocalAddress]: getsockname failing does not invalidate a usable connected socket.
 */
@ExperimentalDatagramApi
@SubclassOptInRequired(InternalSocketApi::class)
interface OnePeerDatagramChannel : Datagrams.OnePeer {
    /** The local endpoint, when the transport surfaces one. */
    val localAddress: LocalAddress

    /** The control-plane capabilities of this socket (§7.2). Consult, never assume. */
    val capabilities: DatagramCapabilities

    /** [send] with the control plane [options]. Never waits; a failure that is not a [DatagramSend.Dropped] throws [DatagramSendException]. */
    fun send(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend

    override fun send(payload: ReadBuffer): DatagramSend = send(payload, DatagramSendOptions.Default)
}

/**
 * A **bound** UDP socket serving many peers (SFU, TURN, ICE, a server, multicast): the any-peer [Datagrams]. What
 * [UdpSocket.bind] and [UdpSocket.bindMulticast] return. Bound by construction, so [localAddress] is plainly non-null.
 *
 * As [OnePeerDatagramChannel] for the control plane, the payload contract and the typed drops; here every send names its
 * destination, and fan-out to many peers is what the non-consuming cursor buys: send the same buffer to each [to] with no
 * `resetForRead()` in between.
 */
@ExperimentalDatagramApi
@SubclassOptInRequired(InternalSocketApi::class)
interface AnyPeerDatagramChannel : Datagrams.AnyPeer {
    /** The bound local endpoint (for ICE local-candidate gathering). Non-null by construction. */
    val localAddress: SocketAddress

    /** The control-plane capabilities of this socket (§7.2). Consult, never assume. */
    val capabilities: DatagramCapabilities

    /** [send] with the control plane [options]. Never waits; a failure that is not a [DatagramSend.Dropped] throws [DatagramSendException]. */
    fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
    ): DatagramSend = send(to, payload, DatagramSendOptions.Default)
}
