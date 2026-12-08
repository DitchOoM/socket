package com.ditchoom.socket.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.flow.DatagramReadResult
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.buffer.managed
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
                val a = UdpSocket.bind("127.0.0.1", 0)
                val b = UdpSocket.bind("127.0.0.1", 0)
                try {
                    val empty = BufferFactory.managed().allocate(0)
                    empty.resetForRead()
                    a.send(empty, to = b.localAddress)
                    assertEquals(0, empty.remaining())
                    val got = assertIs<DatagramReadResult.Received>(b.receive()).datagram
                    assertEquals(0, got.payload.remaining())
                } finally {
                    a.close()
                    b.close()
                }
            }
        }
}
