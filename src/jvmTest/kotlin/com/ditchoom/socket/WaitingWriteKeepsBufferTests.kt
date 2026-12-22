package com.ditchoom.socket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A write that waits for the peer keeps the memory it sends, also when the caller has dropped the buffer and the collector runs.
 *
 * The buffer is larger than the socket buffers of both ends and the peer reads nothing until the collector has run, so the write
 * cannot finish. It starts undispatched: once `launch` returns, it is waiting and nothing but the library refers to the buffer.
 */
class WaitingWriteKeepsBufferTests {
    private val savedAsync = useAsyncChannels
    private val savedBlocking = useNioBlocking

    @AfterTest
    fun restoreClientMode() {
        useAsyncChannels = savedAsync
        useNioBlocking = savedBlocking
    }

    @Test
    fun asynchronousChannel() = peerReceivesWhatWasWritten(async = true, blocking = false)

    @Test
    fun selector() = peerReceivesWhatWasWritten(async = false, blocking = false)

    @Test
    fun blockingChannel() = peerReceivesWhatWasWritten(async = false, blocking = true)

    private fun peerReceivesWhatWasWritten(
        async: Boolean,
        blocking: Boolean,
    ) = runBlocking(Dispatchers.IO) {
        useAsyncChannels = async
        useNioBlocking = blocking
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val client = ClientSocket.allocate()
            client.open(server.localPort, hostname = "127.0.0.1")
            server.accept().use { peer ->
                val writing = launch(start = CoroutineStart.UNDISPATCHED) { client.write(filled()) }
                repeat(2) { collectDroppedBuffers() }
                val counted = direct.memoryUsed
                assertTrue(counted >= SIZE, "the memory of a waiting write was given back: $counted of $SIZE bytes are left")
                val input = peer.getInputStream()
                val bytes = ByteArray(64 * 1024)
                var received = 0
                var wrong = 0
                while (received < SIZE) {
                    val count = input.read(bytes)
                    check(count > 0) { "the connection ended after $received of $SIZE bytes" }
                    for (i in 0 until count) if (bytes[i] != SENT) wrong++
                    received += count
                }
                assertEquals(0, wrong, "$wrong of $received bytes differ from what was written")
                writing.join()
            }
            client.close()
        }
    }

    private fun filled(): PlatformBuffer {
        val buffer = BufferFactory.Default.allocate(SIZE)
        repeat(SIZE) { buffer.writeByte(SENT) }
        buffer.resetForRead()
        return buffer
    }

    /**
     * Drops a buffer twice as large as the written one, so the dropped memory alone holds the loop, and lets the collector run until
     * no more than the written one, and what the library keeps for itself, is counted.
     */
    private fun collectDroppedBuffers() {
        BufferFactory.Default.allocate(DROPPED)
        do {
            System.gc()
            Thread.yield()
        } while (direct.memoryUsed >= SIZE + SPARE)
    }

    private companion object {
        const val SIZE = 32 * 1024 * 1024
        const val DROPPED = 2 * SIZE
        const val SPARE = SIZE / 2
        const val SENT: Byte = 0x5A
        val direct: BufferPoolMXBean =
            ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java).first { it.name == "direct" }
    }
}
