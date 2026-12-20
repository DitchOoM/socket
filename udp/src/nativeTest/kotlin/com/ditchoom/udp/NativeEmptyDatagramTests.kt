package com.ditchoom.udp

import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * An empty datagram without native memory sends and arrives empty. Native-only: the JVM's non-blocking
 * `DatagramChannel` answers an empty datagram with 0, the same answer as a full send buffer, so the JVM
 * channel cannot tell the two apart.
 */
@OptIn(ExperimentalDatagramApi::class)
class NativeEmptyDatagramTests {
    @Test
    fun emptyHeapDatagramSendsAndArrivesEmpty() =
        runBlocking {
            withTimeout(20_000) {
                val a = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
                val b = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
                try {
                    val empty = BufferFactory.managed().allocate(0.bytes)
                    empty.resetForRead()
                    a.send(empty, to = b.localAddress)
                    assertEquals(0, empty.remaining())
                    val got = assertIs<CopiedReceive.Received>(b.receiveCopied()).datagram
                    assertEquals(0, got.payload.remaining())
                } finally {
                    a.close()
                    b.close()
                }
            }
        }
}
