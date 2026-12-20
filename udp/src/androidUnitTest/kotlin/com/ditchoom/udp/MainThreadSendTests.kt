package com.ditchoom.udp

import android.os.Looper
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramReceiveResult
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.testkit.contract.DatagramsContract
import com.ditchoom.io.testkit.contract.DatagramsRig
import com.ditchoom.io.testkit.contract.FullQueue
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Callable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** Runs [block] on the fake Android main thread (see the stand-in `android.os.Looper`) and answers its result. */
private fun <T> onMain(block: () -> T): T = Looper.main.submit(Callable { block() }).get()

@OptIn(ExperimentalDatagramApi::class)
private class MainThreadOnePeerRig(
    override val sender: OnePeerDatagramChannel,
    override val receiver: Datagrams,
    override val senderAsSeenByReceiver: SocketAddress,
) : DatagramsRig {
    override val fullQueue: FullQueue = FullQueue.HostDecides

    override fun send(payload: ReadBuffer): DatagramSend = onMain { sender.send(payload) }

    override fun close() {
        sender.close()
        receiver.close()
    }
}

@OptIn(ExperimentalDatagramApi::class)
private class MainThreadAnyPeerRig(
    override val sender: AnyPeerDatagramChannel,
    override val receiver: Datagrams,
    private val to: SocketAddress,
    override val senderAsSeenByReceiver: SocketAddress,
) : DatagramsRig {
    override val fullQueue: FullQueue = FullQueue.HostDecides

    override fun send(payload: ReadBuffer): DatagramSend = onMain { sender.send(to, payload) }

    override fun close() {
        sender.close()
        receiver.close()
    }
}

/** The `Datagrams` contract with every send made from the main thread: the hand-off is what answers it. */
@OptIn(ExperimentalDatagramApi::class)
internal class MainThreadOnePeerDatagramsContractTests : DatagramsContract() {
    override suspend fun rig(): DatagramsRig {
        val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
        val sender = UdpSocket.connect(Dial.loopback(receiver.localAddress.port), BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
        val seen = sender.localAddress.fold({ it }, { error("the connected socket has no local address") })
        return MainThreadOnePeerRig(sender, receiver, seen)
    }
}

@OptIn(ExperimentalDatagramApi::class)
internal class MainThreadAnyPeerDatagramsContractTests : DatagramsContract() {
    override suspend fun rig(): DatagramsRig {
        val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
        val sender = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
        return MainThreadAnyPeerRig(sender, receiver, receiver.localAddress, sender.localAddress)
    }
}

@OptIn(ExperimentalDatagramApi::class)
class MainThreadSendTests {
    /** Red before the hand-off: a send from the main thread answered `Dropped.Full` and nothing was ever sent. */
    @Test
    fun aSendFromTheMainThreadIsSentAndDelivered() =
        runBlocking {
            val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val sender = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val payload = BufferFactory.Default.allocate(5.bytes)
            try {
                repeat(5) { payload.writeByte(7) }
                payload.resetForRead()
                val answer = onMain { sender.send(receiver.localAddress, payload) }
                assertSame(DatagramSend.Sent, answer)
                assertEquals(5, payload.remaining(), "the caller's buffer is borrowed, not consumed")
                val size = withTimeout(20.seconds) { receiver.receive { it.payload.remaining } }
                assertEquals(5, (size as DatagramReceiveResult.Received).value)
            } finally {
                sender.close()
                receiver.close()
                payload.freeIfNeeded()
            }
        }
}
