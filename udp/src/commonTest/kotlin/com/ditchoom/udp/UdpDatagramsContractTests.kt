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
import com.ditchoom.io.testkit.contract.ReceiverPort
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.transport.datagram.close
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration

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
    override val receiverPort: ReceiverPort,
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
    override val receiverPort: ReceiverPort,
) : DatagramsRig {
    override fun send(payload: ReadBuffer): DatagramSend = sender.send(to, payload)

    override fun close() {
        sender.close()
        receiver.close()
    }
}

/** The real receiver: ended by the suspending close, its address bound again by `UdpSocket.bind`. */
@OptIn(ExperimentalDatagramApi::class)
private class BoundReceiver(
    private val receiver: AnyPeerDatagramChannel,
) : ReceiverPort.Bound {
    private val at = BindTo.at(IpAddress("127.0.0.1"), LocalPort.At(receiver.localAddress.port))

    override suspend fun endReceiver(within: Duration): ReceiverPort.Ended =
        when (receiver.close(Shutdown.Graceful(within))) {
            is ShutdownReport.Clean -> ReceiverPort.Ended.Clean
            is ShutdownReport.Incomplete -> ReceiverPort.Ended.StillHeld
        }

    override suspend fun bindAgain() = UdpSocket.bind(at, bufferFactory = datagramMemory()).close()
}

/** The fabric's mailbox holds this many datagrams. */
private const val MAILBOX = 16

/** The sender's room is the receiver's mailbox, which only a receive empties: nothing drains it while the contract sends. */
private val MAILBOX_FULL = FullQueue.CanBeForced(MAILBOX, EmptyCoroutineContext)

internal class MemoryOnePeerDatagramsContractTests : DatagramsContract() {
    override suspend fun rig(): DatagramsRig {
        val a = SocketAddress(IpAddress("10.0.0.1"), com.ditchoom.address.Port(1000))
        val b = SocketAddress(IpAddress("10.0.0.2"), com.ditchoom.address.Port(2000))
        val (sender, receiver) = MemoryDatagramNetwork(mailboxLen = MAILBOX).connectedPair(a, b)
        return OnePeerRig(
            sender,
            receiver,
            senderAsSeenByReceiver = a,
            fullQueue = MAILBOX_FULL,
            receiverPort = ReceiverPort.NoneOfItsOwn,
        )
    }
}

internal class MemoryAnyPeerDatagramsContractTests : DatagramsContract() {
    override suspend fun rig(): DatagramsRig {
        val a = SocketAddress(IpAddress("10.0.0.1"), com.ditchoom.address.Port(1000))
        val b = SocketAddress(IpAddress("10.0.0.2"), com.ditchoom.address.Port(2000))
        val net = MemoryDatagramNetwork(mailboxLen = MAILBOX)
        return AnyPeerRig(
            net.bind(a),
            net.bind(b),
            to = b,
            senderAsSeenByReceiver = a,
            fullQueue = MAILBOX_FULL,
            receiverPort = ReceiverPort.NoneOfItsOwn,
        )
    }
}

/** Real sockets, the sender connected to the receiver. */
internal class UdpOnePeerDatagramsContractTests : DatagramsContract() {
    override suspend fun rig(): DatagramsRig {
        val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), bufferFactory = datagramMemory())
        val sender =
            UdpSocket.connect(
                com.ditchoom.address.Dial
                    .loopback(receiver.localAddress.port),
                BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
            )
        val seen = sender.localAddress.fold({ it }, { error("the connected socket has no local address") })
        return OnePeerRig(
            sender,
            receiver,
            senderAsSeenByReceiver = seen,
            fullQueue = FullQueue.HostDecides,
            receiverPort = BoundReceiver(receiver),
        )
    }
}

/** Real sockets, the sender bound and naming the receiver on every send. */
internal class UdpAnyPeerDatagramsContractTests : DatagramsContract() {
    override suspend fun rig(): DatagramsRig {
        val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), bufferFactory = datagramMemory())
        val sender = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral), bufferFactory = datagramMemory())
        return AnyPeerRig(
            sender,
            receiver,
            to = receiver.localAddress,
            senderAsSeenByReceiver = sender.localAddress,
            fullQueue = FullQueue.HostDecides,
            receiverPort = BoundReceiver(receiver),
        )
    }
}
