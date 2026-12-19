@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.testsuite.mainthread

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * UDP, every public step on the main-like thread: an addressed bind, a connected channel to
 * `localhost` (so it resolves a name), a send each way, both receives, both closes.
 */
class UdpMainThreadSafetyTest {
    @Test
    fun bindConnectSendReceiveClose() =
        runOnMainLike {
            val server = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            assertOnMainLike("UdpSocket.bind")
            val client = UdpSocket.connect(Dial("localhost", server.localAddress.port.number))
            assertOnMainLike("UdpSocket.connect")
            try {
                client.send(text("ping"))
                val request = assertIs<CopiedReceive.Received>(server.receiveCopied())
                assertOnMainLike("receive")
                assertEquals("ping", request.datagram.payload.utf8())
                server.send(text("pong"), to = request.datagram.peer)
                request.datagram.payload.freeIfNeeded()
                val reply = assertIs<CopiedReceive.Received>(client.receiveCopied())
                assertEquals("pong", reply.datagram.payload.utf8())
                reply.datagram.payload.freeIfNeeded()
            } finally {
                client.close()
                server.close()
            }
            assertOnMainLike("close")
        }

    @Test
    fun resolveAName() =
        runOnMainLike {
            UdpSocket.resolve(Host("localhost"), Port(9))
            assertOnMainLike("UdpSocket.resolve")
        }

    private fun text(s: String): PlatformBuffer =
        BufferFactory.deterministic().allocate(s.length.bytes).apply {
            writeText(s)
            resetForRead()
        }

    private fun PlatformBuffer.utf8(): String = readText(remaining())
}
