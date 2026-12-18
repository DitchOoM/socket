package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.PlatformTcpListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A write cancelled while the kernel is still sending it names the caller's memory until the send ends, and the caller
 * frees or reuses that memory the moment its write returns: so the write returns only once the send is over.
 */
class LinuxCancelledWriteTests {
    @Test
    fun aCancelledWriteReturnsOnlyOnceTheKernelIsDoneWithItsBuffer() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val server = PlatformTcpListener.allocate()
            val accepted = server.bindLoopback()
            val serverJob =
                launch(Dispatchers.Default) {
                    accepted.collect { peer ->
                        try {
                            delay(100.seconds) // never reads: the client's send buffer fills and its send parks
                        } finally {
                            peer.close()
                        }
                    }
                }
            try {
                repeat(ROUNDS) {
                    val client = TcpConnection.allocate() as LinuxTcpConnection
                    client.open(server.port())
                    val message = BufferFactory.deterministic().allocate(SIZE.bytes)
                    message.position(SIZE) // what it holds does not matter, and filling it took a debug build minutes
                    message.resetForRead()
                    val write = launch(Dispatchers.Default) { client.writeAvailable(message, Duration.INFINITE) }
                    withTimeout(20.seconds) { while (client.parkedWriteUserDataForTest() == 0L) delay(2) }
                    write.cancelAndJoin()
                    // The caller is back, and may free `message` now: no send may still name it.
                    assertEquals(0L, client.parkedWriteUserDataForTest(), "the write returned while its send was in flight")
                    message.freeNativeMemory()
                    client.close()
                }
            } finally {
                serverJob.cancel()
                server.close()
            }
        }

    private companion object {
        const val ROUNDS = 10
        const val SIZE = 64 * 1024 * 1024
    }
}
