package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.testkit.contract.DatagramsContract
import com.ditchoom.io.testkit.contract.DatagramsRig
import com.ditchoom.io.testkit.contract.FullQueue
import com.ditchoom.transport.ExperimentalDatagramApi

/**
 * The `Datagrams` contract on the engines of this module: the in-memory fabric, and the real sockets of whichever platform runs
 * the tests (the NIO channels on the JVM and Android, `NWConnection` and POSIX on Apple, `dgram` on Node, io_uring on Linux),
 * each as a one-peer sender (`connect`) and as an any-peer sender (`bind`). Written once here, run by every target that has an
 * engine; the platform's own `UdpSocket` is the factory.
 */
@OptIn(ExperimentalDatagramApi::class)
private class OnePeerRig(
    override val sender: OnePeerDatagramChannel,
    override val receiver: Datagrams,
    override val senderAsSeenByReceiver: SocketAddress,
    override val fullQueue: FullQueue,
) : DatagramsRig {
    override fun send(payload: ReadBuffer): DatagramSend = sender.send(payload)

    override fun close() {
        sender.close()
        receiver.close()
    }
}

@OptIn(ExperimentalDatagramApi::class)
private class AnyPeerRig(
    override val sender: AnyPeerDatagramChannel,
    override val receiver: Datagrams,
    private val to: SocketAddress,
    override val senderAsSeenByReceiver: SocketAddress,
    override val fullQueue: FullQueue,
) : DatagramsRig {
    override fun send(payload: ReadBuffer): DatagramSend = sender.send(to, payload)

    override fun close() {
        sender.close()
        receiver.close()
    }
}

/** The fabric's mailbox holds this many datagrams: a flood of sends past it is the full queue the contract forces. */
private const val MAILBOX = 16

internal class MemoryOnePeerDatagramsContractTests : DatagramsContract() {
    override suspend fun rig(): DatagramsRig {
        val a = SocketAddress(IpAddress("10.0.0.1"), com.ditchoom.address.Port(1000))
        val b = SocketAddress(IpAddress("10.0.0.2"), com.ditchoom.address.Port(2000))
        val (sender, receiver) = MemoryDatagramNetwork(mailboxLen = MAILBOX).connectedPair(a, b)
        return OnePeerRig(sender, receiver, senderAsSeenByReceiver = a, fullQueue = FullQueue.CanBeForced)
    }
}

internal class MemoryAnyPeerDatagramsContractTests : DatagramsContract() {
    override suspend fun rig(): DatagramsRig {
        val a = SocketAddress(IpAddress("10.0.0.1"), com.ditchoom.address.Port(1000))
        val b = SocketAddress(IpAddress("10.0.0.2"), com.ditchoom.address.Port(2000))
        val net = MemoryDatagramNetwork(mailboxLen = MAILBOX)
        return AnyPeerRig(net.bind(a), net.bind(b), to = b, senderAsSeenByReceiver = a, fullQueue = FullQueue.CanBeForced)
    }
}

/** Real sockets, the sender connected to the receiver. */
internal class UdpOnePeerDatagramsContractTests : DatagramsContract() {
    override suspend fun rig(): DatagramsRig {
        val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
        val sender =
            UdpSocket.connect(
                com.ditchoom.address.Dial
                    .loopback(receiver.localAddress.port),
                BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
            )
        val seen = sender.localAddress.fold({ it }, { error("the connected socket has no local address") })
        return OnePeerRig(sender, receiver, senderAsSeenByReceiver = seen, fullQueue = FullQueue.HostDecides)
    }
}

/** Real sockets, the sender bound and naming the receiver on every send. */
internal class UdpAnyPeerDatagramsContractTests : DatagramsContract() {
    override suspend fun rig(): DatagramsRig {
        val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
        val sender = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
        return AnyPeerRig(
            sender,
            receiver,
            to = receiver.localAddress,
            senderAsSeenByReceiver = sender.localAddress,
            fullQueue = FullQueue.HostDecides,
        )
    }
}
