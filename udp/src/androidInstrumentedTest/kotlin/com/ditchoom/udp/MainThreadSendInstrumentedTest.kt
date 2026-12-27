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
import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
            val throwing =
                StrictMode.ThreadPolicy
                    .Builder()
                    .detectNetwork()
                    .penaltyDeathOnNetwork()
                    .build()
            StrictMode.setThreadPolicy(throwing)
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
            val sender =
                UdpSocket.connect(
                    Dial.loopback(receiver.localAddress.port),
                    BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                )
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
                val to = UdpSocket.resolve(Host("240.0.0.1"), Port(9)).getOrElse { error("$it") }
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
     * Bytes a thread allocates per send, by ART's per-thread allocation counter (so a loop thread's or the collector's work is not
     * in it). A send off the main thread allocates nothing. On the main thread the one object is the platform's own snapshot of
     * the app's policy, which `StrictMode.getThreadPolicy()` makes anew on every call (see
     * [thePlatformMakesANewPolicySnapshotPerCall]) and which the library needs to put the policy back exactly: 24 bytes, and the
     * lifted policy ([StrictMode.ThreadPolicy.LAX]) is a platform constant, so nothing else is built.
     */
    @Suppress("DEPRECATION")
    @Test
    fun aMainThreadSendAllocatesOnlyThePlatformsPolicySnapshot() =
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
                assertEquals("a send off the main thread allocates nothing", 0L, elsewhere)
                assertTrue(
                    "a main-thread send builds nothing but the platform's snapshot: $onMain B",
                    onMain <= PLATFORM_POLICY_SNAPSHOT_BYTES,
                )
            } finally {
                sender.close()
                receiver.close()
                data.freeIfNeeded()
            }
        }

    /**
     * Why the library cannot key a cache on the app's policy object: the platform answers a new one per call. (Should this ever
     * fail, the snapshot could be cached and a main-thread send would allocate nothing.)
     */
    @Test
    fun thePlatformMakesANewPolicySnapshotPerCall() {
        val (a, b) = onMain { StrictMode.getThreadPolicy() to StrictMode.getThreadPolicy() }
        assertNotSame(a, b)
    }

    private companion object {
        /** One `StrictMode.ThreadPolicy` on ART: header, mask, listener, executor. */
        const val PLATFORM_POLICY_SNAPSHOT_BYTES = 24L
    }
}
