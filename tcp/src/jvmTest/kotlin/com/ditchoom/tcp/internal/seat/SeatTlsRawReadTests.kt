package com.ditchoom.tcp.internal.seat

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * TLS's raw read on the loop ([SeatTcpConnection.read] into a buffer) asks for one record's worth at a time. Records
 * already waiting in the socket must all arrive, in order and whole, however the seat's chunks cut across the record
 * boundaries: what a chunk holds beyond the record asked for stays the seat's for the next ask.
 */
class SeatTlsRawReadTests {
    @Test
    fun recordsWaitingInTheSocketArriveWholeAndInOrderAcrossChunkBoundaries() =
        runBlocking {
            val release = CountDownLatch(1)
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                thread(name = "raw-read-writer") {
                    server.accept().use { peer ->
                        peer.getOutputStream().write(ByteArray(RECORDS * RECORD) { (it % 251).toByte() })
                        peer.getOutputStream().flush()
                        // The peer holds the connection open until the test has read it all.
                        release.await()
                    }
                }
                val client = SeatTcpClientConnection(TcpConfig.client(TransportConfig.Default.leaked()), NetworkBinding.DefaultRoute)
                try {
                    client.open(Dial(InetAddress.getLoopbackAddress().hostAddress, server.localPort))
                    val record = BufferFactory.Default.allocate(RECORD.bytes).unwrapFully() as BaseJvmBuffer
                    var total = 0
                    withTimeout(10.seconds) {
                        while (total < RECORDS * RECORD) {
                            record.resetForWrite()
                            val n = client.read(record, Duration.INFINITE)
                            for (i in 0 until n) {
                                assertEquals(((total + i) % 251).toByte(), record.byteBuffer.get(i), "byte ${total + i}")
                            }
                            total += n
                        }
                    }
                    assertEquals(RECORDS * RECORD, total)
                } finally {
                    client.close()
                    release.countDown()
                }
            }
        }

    private companion object {
        /** A whole TLS record's ciphertext, as TLS's ciphertext buffer asks for. */
        const val RECORD = 16_709
        const val RECORDS = 12
    }
}
