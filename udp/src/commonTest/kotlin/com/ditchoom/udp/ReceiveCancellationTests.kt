@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A receive parked on a socket nobody is sending to ends when its coroutine is cancelled, with the
 * socket still open — and the socket still serves the next receive.
 *
 * A socket is not always its reader's to close: a connection riding a port another party owns cancels
 * its reader and must not close the socket, so a receive that only a close or a datagram could end
 * would hold that connection's teardown until the peer happened to send again.
 */
class ReceiveCancellationTests {
    @Test
    fun aParkedReceiveEndsWhenItsCoroutineIsCancelled() =
        runTest {
            withContext(Dispatchers.Default) {
                val socket =
                    UdpSocket.bind(
                        BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                        bufferFactory = datagramMemory(BufferFactory.deterministic()),
                    )
                try {
                    // Started here, so it waits by the time this goes on: nothing was sent to the socket.
                    val parked = async(start = CoroutineStart.UNDISPATCHED) { socket.receiveCopied() }
                    parked.cancel()
                    val ended = withTimeoutOrNull(HANG_GUARD) { runCatching { parked.await() } }
                    assertTrue(ended != null, "a cancelled receive on an open socket did not end")
                    assertTrue(socket.isOpen, "cancelling a receive must not close the socket")

                    val sender =
                        UdpSocket.bind(
                            BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                            bufferFactory = datagramMemory(BufferFactory.deterministic()),
                        )
                    try {
                        val payload = BufferFactory.deterministic().allocate(4.bytes)
                        payload.writeInt(0x51554943)
                        payload.resetForRead()
                        sender.send(resolved(Host("127.0.0.1"), Port(socket.localAddress.port.number)), payload)
                        val next = withTimeoutOrNull(HANG_GUARD) { socket.receiveCopied() }
                        val received =
                            assertIs<CopiedReceive.Received>(next, "the socket must still receive after a cancelled receive")
                        assertEquals(0x51554943, received.datagram.payload.readInt())
                        received.datagram.payload.freeNativeMemory()
                    } finally {
                        sender.close()
                    }
                } finally {
                    socket.close()
                }
            }
        }

    /**
     * The same for a channel connected to one peer (on Apple that is a Network.framework connection, whose receive can only be given up by
     * cancelling the connection): a receive that a timeout ends leaves the channel open, and the datagram that comes later is the next one's.
     */
    @Test
    fun aParkedReceiveOnAConnectedChannelEndsWhenItsCoroutineIsCancelledAndTheChannelHearsTheNextDatagram() =
        runTest {
            withContext(Dispatchers.Default) {
                val peer =
                    UdpSocket.bind(
                        BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                        bufferFactory = datagramMemory(BufferFactory.deterministic()),
                    )
                val client =
                    UdpSocket.connect(
                        Dial("127.0.0.1", peer.localAddress.port.number),
                        bufferFactory = datagramMemory(BufferFactory.deterministic()),
                    )
                try {
                    val parked = async(start = CoroutineStart.UNDISPATCHED) { client.receiveCopied() }
                    parked.cancel()
                    val ended = withTimeoutOrNull(HANG_GUARD) { runCatching { parked.await() } }
                    assertTrue(ended != null, "a cancelled receive on an open channel did not end")
                    assertTrue(client.isOpen, "cancelling a receive must not close the channel")

                    // The peer learns the client's port from a datagram of the client's, then answers it.
                    val hello = BufferFactory.deterministic().allocate(1.bytes)
                    hello.writeByte(1)
                    hello.resetForRead()
                    client.send(hello)
                    val asked = assertIs<CopiedReceive.Received>(withTimeoutOrNull(HANG_GUARD) { peer.receiveCopied() })
                    val payload = BufferFactory.deterministic().allocate(4.bytes)
                    payload.writeInt(0x51554943)
                    payload.resetForRead()
                    peer.send(asked.datagram.peer, payload)
                    asked.datagram.payload.freeNativeMemory()
                    val next = withTimeoutOrNull(HANG_GUARD) { client.receiveCopied() }
                    val received = assertIs<CopiedReceive.Received>(next, "the channel must still receive after a cancelled receive")
                    assertEquals(0x51554943, received.datagram.payload.readInt())
                    received.datagram.payload.freeNativeMemory()
                } finally {
                    client.close()
                    peer.close()
                }
            }
        }

    private companion object {
        /** Not a time the test measures: how long a test that would hang waits before it is red. */
        val HANG_GUARD = 10.seconds
    }
}
