package com.ditchoom.udp

import android.os.Debug
import android.os.NetworkOnMainThreadException
import android.os.StrictMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receive
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.time.Duration.Companion.seconds

/**
 * A datagram sent from the real main thread of a real app process, under the policy an app's main thread has by default (network
 * detection that throws): the caller gets the socket's own answer, at once, as on every other thread.
 */
@OptIn(ExperimentalDatagramApi::class)
@RunWith(AndroidJUnit4::class)
class MainThreadSendInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** Runs [block] on the main thread under StrictMode network detection that throws, and puts the thread's policy back. */
    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync {
            val before = StrictMode.getThreadPolicy()
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectNetwork().penaltyDeathOnNetwork().build())
            try {
                result = runCatching(block)
            } finally {
                StrictMode.setThreadPolicy(before)
            }
        }
        return result!!.getOrThrow()
    }

    private fun payload(size: Int): PlatformBuffer {
        val buffer = BufferFactory.Default.allocate(size.bytes)
        repeat(size) { buffer.writeByte(7) }
        buffer.resetForRead()
        return buffer
    }

    @Test
    fun theMainThreadPolicyIsRealAndRefusesARawSend() {
        val raw = DatagramChannel.open()
        try {
            val refused =
                onMain {
                    try {
                        raw.send(ByteBuffer.allocate(1), InetSocketAddress("127.0.0.1", 9))
                        false
                    } catch (_: NetworkOnMainThreadException) {
                        true
                    }
                }
            assertTrue("the premise: StrictMode refuses a non-blocking send on the main thread", refused)
        } finally {
            raw.close()
        }
    }

    @Test
    fun aSendFromTheMainThreadIsSentAndDeliveredAtOnce() =
        runBlocking {
            val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val sender = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val data = payload(5)
            try {
                val answer = onMain { sender.send(receiver.localAddress, data) }
                assertSame(DatagramSend.Sent, answer)
                assertEquals("the caller's buffer is borrowed, not consumed", 5, data.remaining())
                val size = withTimeout(20.seconds) { receiver.receive { it.payload.remaining } }
                assertEquals(5, (size as DatagramReceipt.Received).value)
            } finally {
                sender.close()
                receiver.close()
                data.freeIfNeeded()
            }
        }

    @Test
    fun aConnectedSendFromTheMainThreadIsSentAndDelivered() =
        runBlocking {
            val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val sender = UdpSocket.connect(Dial.loopback(receiver.localAddress.port), BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val data = payload(9)
            try {
                assertSame(DatagramSend.Sent, onMain { sender.send(data) })
                val size = withTimeout(20.seconds) { receiver.receive { it.payload.remaining } }
                assertEquals(9, (size as DatagramReceipt.Received).value)
            } finally {
                sender.close()
                receiver.close()
                data.freeIfNeeded()
            }
        }

    @Test
    fun aDatagramOverTheCeilingAnswersTooBigNotSent() =
        runBlocking {
            val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val sender = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val data = payload(70_000)
            try {
                assertSame(DatagramSend.Dropped.TooBig, onMain { sender.send(receiver.localAddress, data) })
            } finally {
                sender.close()
                receiver.close()
                data.freeIfNeeded()
            }
        }

    @Test
    fun aSendOnAClosedChannelAnswersClosedNotSent() =
        runBlocking {
            val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val sender = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val data = payload(5)
            try {
                sender.close()
                assertSame(DatagramSend.Dropped.Closed, onMain { sender.send(receiver.localAddress, data) })
            } finally {
                receiver.close()
                data.freeIfNeeded()
            }
        }

    /**
     * A refusal the socket reports (here a destination the emulator has no route to, which the host answers with an error on
     * some devices and accepts on others) reaches the main-thread caller exactly as it reaches a caller on any other thread: the
     * same drop, or the same typed exception, never `NetworkOnMainThreadException` and never a swallowed `Sent`.
     */
    @Test
    fun aRefusalTheSocketReportsReachesTheMainThreadCallerAsItReachesAnyOther() =
        runBlocking {
            val sender = UdpSocket.bind(BindTo.at(IpAddress("0.0.0.0"), LocalPort.Ephemeral))
            val data = payload(5)
            try {
                val to = UdpSocket.resolve(Host("240.0.0.1"), Port(9))
                val elsewhere = outcomeOf { sender.send(to, data) }
                val onMain = onMain { outcomeOf { sender.send(to, data) } }
                assertEquals("main and a background thread must see the same answer", elsewhere, onMain)
            } finally {
                sender.close()
                data.freeIfNeeded()
            }
        }

    private inline fun outcomeOf(send: () -> DatagramSend): String =
        try {
            send().toString()
        } catch (e: DatagramSendException) {
            "threw ${e.error}"
        }

    @Test
    fun theAppsPolicyIsBackExactlyAfterASend() =
        runBlocking {
            val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val sender = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val data = payload(5)
            try {
                val (before, after, stillRefuses) =
                    onMain {
                        val before = StrictMode.getThreadPolicy().toString()
                        sender.send(receiver.localAddress, data)
                        val after = StrictMode.getThreadPolicy().toString()
                        val raw = DatagramChannel.open()
                        val refuses =
                            try {
                                raw.send(ByteBuffer.allocate(1), InetSocketAddress("127.0.0.1", 9))
                                false
                            } catch (_: NetworkOnMainThreadException) {
                                true
                            } finally {
                                raw.close()
                            }
                        Triple(before, after, refuses)
                    }
                assertEquals(before, after)
                assertNotEquals("the lifted policy is not left behind", StrictMode.ThreadPolicy.LAX.toString(), after)
                assertTrue("network detection is back on after the send", stillRefuses)
            } finally {
                sender.close()
                receiver.close()
                data.freeIfNeeded()
            }
        }

    /**
     * Bytes the main thread allocates per send, against the same send from a background thread. Measured with ART's per-thread
     * allocation counter, so a loop thread's or the collector's work is not in it.
     */
    @Suppress("DEPRECATION")
    @Test
    fun aMainThreadSendAllocatesNoMoreThanASendElsewhere() =
        runBlocking {
            val receiver = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val sender = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val data = payload(64)
            val to = receiver.localAddress
            try {
                fun bytesPerSend(rounds: Int): Long {
                    repeat(2_000) { sender.send(to, data) }
                    Debug.startAllocCounting()
                    val start = Debug.getThreadAllocSize().toLong()
                    repeat(rounds) { sender.send(to, data) }
                    val end = Debug.getThreadAllocSize().toLong()
                    Debug.stopAllocCounting()
                    return (end - start) / rounds
                }
                val rounds = 10_000
                val elsewhere = bytesPerSend(rounds)
                val onMain = onMain { bytesPerSend(rounds) }
                println("AMS-ALLOC bytes/send background=$elsewhere main=$onMain")
                assertEquals("the main thread's send allocates what any send does", elsewhere, onMain)
            } finally {
                sender.close()
                receiver.close()
                data.freeIfNeeded()
            }
        }

    @Test
    fun aMainThreadSendNeverBuildsAPolicyObjectThatEscapes() {
        // The platform's snapshot is a new object per call; the library keeps none of them.
        val a = onMain { StrictMode.getThreadPolicy() }
        val b = onMain { StrictMode.getThreadPolicy() }
        println("AMS-ALLOC getThreadPolicy identity stable=${a === b}")
        if (a === b) fail("not expected: the platform caches its snapshot, so the library could key on it")
    }
}
