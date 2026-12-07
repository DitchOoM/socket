package com.ditchoom.socket.nio2

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.socket.TransportConfig
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * TLS's raw read on NIO2 ([AsyncBaseClientSocket.read] into a buffer): it asks for one record's worth at a time, and
 * each socket read is a whole asynchronous operation (a completion handler, a hand-off to the reader). Bytes already
 * waiting in the socket must come in chunks of [com.ditchoom.socket.IoTuning.readBufferSize], several records each, not
 * one socket read per record.
 */
class Nio2TlsRawReadTests {
    @Test
    fun recordsWaitingInTheSocketComeInChunksNotOneReadPerRecord() =
        runBlocking {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                val written =
                    thread(name = "raw-read-writer") {
                        server.accept().use { peer ->
                            peer.getOutputStream().write(ByteArray(RECORDS * RECORD) { it.toByte() })
                            peer.getOutputStream().flush()
                            Thread.sleep(30_000)
                        }
                    }
                val client = AsyncClientSocket(TransportConfig())
                try {
                    client.open(server.localPort, InetAddress.getLoopbackAddress().hostAddress)
                    val record = BufferFactory.Default.allocate(RECORD).unwrapFully() as BaseJvmBuffer
                    var total = 0
                    withTimeout(10.seconds) {
                        while (total < RECORDS * RECORD) {
                            record.resetForWrite()
                            total += client.read(record, Duration.INFINITE)
                        }
                    }
                    assertEquals(RECORDS * RECORD, total)
                    assertTrue(
                        client.socketReadsStarted <= RECORDS / 2,
                        "${client.socketReadsStarted} socket reads for $RECORDS records' bytes: one per record",
                    )
                } finally {
                    client.close()
                    written.interrupt()
                }
            }
        }

    private companion object {
        /** A whole TLS record's ciphertext, as TLS's ciphertext buffer asks for. */
        const val RECORD = 16_709
        const val RECORDS = 12
    }
}
