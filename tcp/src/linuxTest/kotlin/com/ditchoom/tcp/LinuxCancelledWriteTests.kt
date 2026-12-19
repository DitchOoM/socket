package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.transport.PlatformTcpListener
import com.ditchoom.transport.TcpConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A write cancelled while the kernel is still sending it names the caller's memory, and the caller frees or reuses that memory
 * the moment its write returns. The kernel is asked to end that send; the unsent rest is copied, the caller returns, and the
 * message goes on from the copy: the connection stays up, and what the peer never reads is held by the connection, which ends it
 * when it closes.
 */
class LinuxCancelledWriteTests {
    @Test
    fun aCancelledWriteLeavesAtOnceAndItsMessageFinishesFromACopy() =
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
                    client.open(Dial("localhost", server.port().number))
                    val message = BufferFactory.deterministic().allocate(SIZE.bytes)
                    message.position(SIZE) // what it holds does not matter, and filling it took a debug build minutes
                    message.resetForRead()
                    val write = launch(Dispatchers.Default) { client.writeAvailable(message, Duration.INFINITE) }
                    withTimeout(20.seconds) { while (client.parkedWriteUserDataForTest() == 0L) delay(2) }
                    write.cancelAndJoin()
                    // The caller is back although the peer reads nothing, and may free `message` now: the send it was in was ended and
                    // the message goes on from a copy, on a connection that is still up.
                    assertTrue(client.isOpen, "a cancel after the message started must not end the connection")
                    message.freeNativeMemory()
                    client.close()
                }
            } finally {
                serverJob.cancel()
                server.close()
            }
        }

    private companion object {
        const val ROUNDS = 3
        const val SIZE = 64 * 1024 * 1024
    }
}
