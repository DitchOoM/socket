package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.outcome.getOrElse
import com.ditchoom.io.write
import com.ditchoom.buffer.writeText
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import com.ditchoom.transport.readString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A recv that completed with bytes took them out of the socket, so a reader cancelled before it resumes must
 * not lose them: the next read returns them. Each test steps the reader's dispatcher so the cancellation lands
 * exactly between the recv's completion and the reader's resumption.
 */
class LinuxCancelledReadKeepsBytesTests {
    /** The connecting side's read ([LinuxTcpConnection]). */
    @Test
    fun aClientReadCancelledAfterItsRecvCompletedLeavesTheBytesForTheNextRead() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            val server = PlatformTcpListener.allocate()
            val accepted = server.bindLoopback()
            val serverSide = CompletableDeferred<TcpConnection>()
            val collection = launch { accepted.collect { serverSide.complete(it) } }
            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            try {
                client.open(Dial("127.0.0.1", server.port()))
                val peer = serverSide.await()
                assertCancelledReadKeepsBytes(reader = client, writer = peer)
                peer.close()
            } finally {
                collection.cancel()
                client.close()
                server.close()
            }
        }

    /** The accepting side's read ([LinuxSocketWrapper]). */
    @Test
    fun anAcceptedSocketReadCancelledAfterItsRecvCompletedLeavesTheBytesForTheNextRead() =
        runTestNoTimeSkipping(timeout = 30.seconds) {
            val server = PlatformTcpListener.allocate()
            val accepted = server.bindLoopback()
            val serverSide = CompletableDeferred<TcpConnection>()
            val collection = launch { accepted.collect { serverSide.complete(it) } }
            val client = TcpConnection.allocate(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            try {
                client.open(Dial("127.0.0.1", server.port()))
                val peer = serverSide.await()
                assertCancelledReadKeepsBytes(reader = peer, writer = client)
                peer.close()
            } finally {
                collection.cancel()
                client.close()
                server.close()
            }
        }

    private suspend fun assertCancelledReadKeepsBytes(
        reader: TcpConnection,
        writer: TcpConnection,
    ) {
        val stepped = SteppedDispatcher()
        val cancelled = CoroutineScope(stepped).async { reader.readBuffer(10.seconds) }
        stepped.next().run() // the read starts and parks in its recv
        writer.write { writeText("kept-bytes") }.getOrElse { error("not written: $it") }
        val resumption = stepped.next() // the recv completed with the bytes; the reader has not resumed
        cancelled.cancel()
        resumption.run()
        stepped.runQueued()
        assertTrue(cancelled.isCancelled, "the reader was cancelled before it resumed")
        val text =
            try {
                reader.readString(deadline = 2.seconds)
            } catch (e: Throwable) {
                fail("the bytes the cancelled recv took from the socket were dropped; the next read failed with: $e")
            }
        assertEquals("kept-bytes", text)
    }
}
