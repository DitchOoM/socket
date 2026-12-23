package com.ditchoom.tcp

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.time.Duration.Companion.seconds

/** What Android's channels do to a caller with a pending interrupt, and that ours do not pass it on. */
@RunWith(AndroidJUnit4::class)
class InterruptedCallerInstrumentedTest {
    @After
    fun leaveNoInterrupt() {
        Thread.interrupted()
    }

    /** The system's half, which `InterruptedCallerTests` models: a non-blocking channel closes itself. */
    @Test
    fun androidClosesANonBlockingChannelOfAnInterruptedCaller() {
        ServerSocketChannel.open().use { server ->
            server.socket().bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            SocketChannel.open(server.socket().localSocketAddress).use { client ->
                client.configureBlocking(false)
                Thread.currentThread().interrupt()
                assertThrows(ClosedByInterruptException::class.java) { client.write(ByteBuffer.allocate(1)) }
                Thread.interrupted()
                assertFalse("this Android leaves the channel open", client.isOpen)
            }
        }
    }

    @Test
    fun anInterruptedCallerAcceptsWritesAndReads() {
        val server = PlatformTcpListener.allocate()
        runBlocking {
            val accepted = server.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            SocketChannel.open(InetSocketAddress(InetAddress.getByName("127.0.0.1"), server.port().number)).use { peer ->
                peer.write(ByteBuffer.wrap("ping".toByteArray()))
                val served = CompletableDeferred<Unit>()
                // Unconfined and started here: the accept, the write and the read are called on this thread, which is interrupted.
                val serving =
                    launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                        Thread.currentThread().interrupt()
                        accepted.collect { connection ->
                            connection.write(Deadline.Within(5.seconds)) { writeText("pong") }.orThrow()
                            val read = connection.read(Deadline.Within(5.seconds)) { readString() }.orReturn { error("no data: $it") }
                            assertTrue("the interrupt was swallowed", Thread.interrupted())
                            assertEquals("ping", read)
                            served.complete(Unit)
                            connection.close()
                        }
                    }
                Thread.interrupted()
                assertTrue("the accept flow ended with the caller's interrupt", served.isCompleted)
                val answer = ByteBuffer.allocate(4)
                while (answer.hasRemaining()) check(peer.read(answer) >= 0) { "the connection ended" }
                assertEquals("pong", String(answer.array()))
                assertTrue("the listener went with the interrupt", server.isListening())
                serving.cancel()
            }
            server.close()
        }
    }
}
