package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeBytes
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Who owns an outstanding Network.framework receive or send: the connection, not the caller that
 * happened to be waiting on it. Network.framework has no per-operation cancel, so a caller that
 * is cancelled leaves its operation running, and the operation's result must still land somewhere
 * the next caller can reach.
 */
class AppleTcpInFlightOwnershipTests {
    private fun bytesOf(text: String): com.ditchoom.buffer.ReadBuffer {
        val b = BufferFactory.Default.allocate(text.length.bytes)
        b.writeBytes(text.encodeToByteArray())
        b.resetForRead()
        return b
    }

    private fun com.ditchoom.buffer.ReadBuffer.text(): String = readText(remaining())

    /** Reads until [wanted] bytes arrive or a read times out. */
    private suspend fun TcpEngine.readUpTo(
        wanted: Int,
        deadline: Duration = 2.seconds,
    ): String {
        val sb = StringBuilder()
        try {
            while (sb.length < wanted) sb.append(readBuffer(deadline).text())
        } catch (thrown: TransportException) {
            if (thrown.failure !is TransportFailure.Timeout) throw thrown
        }
        return sb.toString()
    }

    /** S1: a read cancelled from outside must not strand the bytes its native receive later collects. */
    @Test
    fun cancelledReadDoesNotLoseTheBytesItsReceiveCollects() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val server = PlatformTcpListener.allocate()
            val flow = server.bindLoopback()
            val accepted = CompletableDeferred<TcpConnection>()
            val serverJob = launch(Dispatchers.Default) { flow.collect { accepted.complete(it.asTestConnection()) } }
            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))
            val peer = accepted.await()

            val reader = launch(Dispatchers.Default) { client.readBuffer(Duration.INFINITE) }
            delay(300.milliseconds) // the receive is posted and waiting
            reader.cancelAndJoin()

            peer.writeOrThrow(bytesOf("A"), 5.seconds)
            delay(300.milliseconds) // "A" reaches the receive the cancelled reader left outstanding
            peer.writeOrThrow(bytesOf("B"), 5.seconds)

            assertEquals("AB", client.readUpTo(2), "bytes collected by the cancelled reader's receive were lost")
            client.close()
            peer.closeInBackground()
            server.close()
            serverJob.cancelAndJoin()
        }

    /** S2: a write cancelled from outside returned the buffer; the late completion must leave it alone. */
    @Test
    fun cancelledWriteDoesNotMoveTheCallersBufferPosition() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            val server = PlatformTcpListener.allocate()
            val flow = server.bindLoopback()
            val accepted = CompletableDeferred<TcpConnection>()
            val serverJob = launch(Dispatchers.Default) { flow.collect { accepted.complete(it.asTestConnection()) } }
            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            client.open(Dial("127.0.0.1", server.port()))
            val peer = accepted.await()

            val size = 64 * 1024 * 1024
            val big = BufferFactory.Default.allocate(size.bytes)
            big.position(size)
            big.resetForRead()
            // Undispatched: the send is posted to Network.framework when launch returns, and the peer reads nothing, so it is
            // parked on back-pressure (64 MiB past every buffer between the two).
            val writer = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { client.writeOrThrow(big, Duration.INFINITE) }
            assertTrue(writer.isActive, "the write finished before the peer read anything; the test cannot park a send")
            writer.cancelAndJoin()
            assertEquals(0, big.position(), "the cancelled write moved the position before any completion")

            // The peer drains; every queued send completes now, on a dispatch thread.
            var drained = 0L
            try {
                while (drained < size) drained += peer.readBuffer(2.seconds).remaining()
            } catch (thrown: TransportException) {
                if (thrown.failure !is TransportFailure.Timeout) throw thrown
            }
            // Sends complete in the order they were posted: once a later send has completed, every earlier completion has run.
            client.writeOrThrow(bytesOf("end"), 5.seconds)
            assertEquals(0, big.position(), "a late send completion advanced a buffer the caller owns again (drained=$drained)")
            client.close()
            peer.closeInBackground()
            server.close()
            serverJob.cancelAndJoin()
        }

    /** U1: `write(...); close()` must deliver every byte whose write returned. */
    @Test
    fun writeThenCloseDeliversEveryByte() =
        runTestNoTimeSkipping(timeout = 120.seconds) {
            repeat(5) { round ->
                val server = PlatformTcpListener.allocate()
                val flow = server.bindLoopback()
                val total = CompletableDeferred<Long>()
                val serverJob =
                    launch(Dispatchers.Default) {
                        flow.collect { peer ->
                            launch(Dispatchers.Default) {
                                var n = 0L
                                delay(200.milliseconds) // the bytes sit queued in the stack when the client closes
                                try {
                                    while (true) n += peer.readBuffer(10.seconds).remaining()
                                } catch (_: TransportException) {
                                }
                                total.complete(n)
                                peer.close()
                            }
                        }
                    }
                val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
                client.open(Dial("127.0.0.1", server.port()))
                val size = 16 * 1024 * 1024
                val buf = BufferFactory.Default.allocate(size.bytes)
                buf.position(size)
                buf.resetForRead()
                client.writeOrThrow(buf, 30.seconds)
                client.close()
                assertEquals(size.toLong(), total.await(), "round $round: bytes lost between write() returning and close()")
                server.close()
                serverJob.cancelAndJoin()
            }
        }
}
