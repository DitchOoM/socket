@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.bytesOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A read ends with [End.PeerFinished] only for the peer's graceful close. A peer's RST is [End.PeerReset], and a
 * read that this side's own close cut short ends with this side's close; neither may read as a clean end-of-stream,
 * or the caller takes a failure for a finished exchange.
 *
 * The peer is a [RawTcpPeer], made with the platform's own sockets, so it can end a connection with a
 * RST (`SO_LINGER` 0), which this library never does on purpose. The reads are on the server's side
 * of the connection.
 */
class ReadEndsTruthfullyTests {
    @Test
    fun aPeerResetWithNoDataReadsAsReset() =
        withAcceptedRawPeer { accepted, peer ->
            peer.reset()
            val (bytes, end) = readUntilEnd(accepted)
            assertEquals(0, bytes.size)
            assertEquals(End.PeerReset::class, end::class, "a RST from the peer must read as Reset")
        }

    /**
     * The order that made the TLS cut relay flaky, forced: the peer's RST is already read when our half-close comes. No FIN can go
     * on a reset connection, so the answer is the End that actually ended it, [End.PeerReset], on every platform, never success
     * and never [End.WeClosed] (this side did not close it). A RST no read has seen yet is not asserted: the platform learns it
     * on its own time (measured: JVM, macOS, Node and Linux each accepted the FIN in that order), so there is no forced order for it.
     */
    @Test
    fun aHalfCloseAfterTheReadSawThePeersResetAnswersPeerReset() =
        withAcceptedRawPeer { accepted, peer ->
            peer.reset()
            val (_, end) = readUntilEnd(accepted)
            assertEquals(End.PeerReset::class, end::class, "a RST from the peer must read as Reset")
            assertHalfCloseAnswersPeerReset(accepted)
        }

    private suspend fun assertHalfCloseAnswersPeerReset(accepted: TcpConnection) {
        val answer = accepted.closeWrite().fold({ fail("closeWrite succeeded on a reset connection: no FIN can go on it") }, { it })
        assertEquals(End.PeerReset::class, answer::class, "closeWrite on a reset connection answered $answer")
    }

    @Test
    fun aPeerResetAfterDataReadsWhatArrivedThenReset() =
        withAcceptedRawPeer { accepted, peer ->
            peer.write(PAYLOAD)
            delay(50.milliseconds) // let the bytes land before the RST
            peer.reset()
            val (bytes, end) = readUntilEnd(accepted)
            assertTrue(PAYLOAD.copyOf(bytes.size).contentEquals(bytes), "read ${bytes.toList()}, not a prefix of the payload")
            assertEquals(End.PeerReset::class, end::class, "a RST from the peer must read as Reset, after ${bytes.size} bytes")
        }

    /** The graceful close stays [End.PeerFinished], on Apple by way of NW's ENODATA on the read after the FIN. */
    @Test
    fun aPeerGracefulCloseAfterDataReadsTheDataThenEnd() =
        withAcceptedRawPeer { accepted, peer ->
            peer.write(PAYLOAD)
            peer.close()
            val (bytes, end) = readUntilEnd(accepted)
            assertTrue(PAYLOAD.contentEquals(bytes), "read ${bytes.toList()}")
            assertEquals<Any>(End.PeerFinished, end)
        }

    @Test
    fun aReadThisSidesCloseCutsShortEndsWithThisSidesCloseNotTheEnd() =
        withAcceptedRawPeer { accepted, _ ->
            val parked =
                async(start = CoroutineStart.UNDISPATCHED) {
                    accepted.read(Deadline.Within(5.seconds)) { }
                }
            delay(100.milliseconds) // the read is outstanding in the platform
            accepted.closeInBackground()
            val outcome = withTimeout(5.seconds) { parked.await() }
            val why = outcome.fold({ fail("a read cut short by this side's close returned $it") }, { it })
            assertTrue(why !== End.PeerFinished, "this side's close is not the peer's EOF: $why")
            assertEquals(LinkFailures.weClosed, why)
        }

    /** After this side's close, a read ends with this side's close instead of claiming the peer's EOF. */
    @Test
    fun aReadAfterThisSidesCloseEndsWithThisSidesCloseNotTheEnd() =
        withAcceptedRawPeer { accepted, _ ->
            accepted.closeInBackground()
            val why = accepted.read(Deadline.Within(1.seconds)) { }.fold({ fail("a read after this side's close returned $it") }, { it })
            assertTrue(why !== End.PeerFinished, "$why")
            assertEquals(LinkFailures.weClosed, why)
        }

    // ---- our write learns how the connection ended before a read asks ----

    /** [end] is the peer's reset; where the system does not always name it so ([HostNeed.ResetNamedDuringWrites]), its own word for it will do. */
    private fun assertThePeersResetDuringAWrite(
        end: Any,
        what: String,
    ) {
        val mayBeAborted = hostLacks(HostNeed.ResetNamedDuringWrites) != null
        val aborted = end is End.Lost && end.why == LossKind.DestroyedByOs
        assertTrue(end is End.PeerReset || (mayBeAborted && aborted), what)
    }

    /** The write is told of the reset first: the read after it tells the reset too, and so does every read after that. */
    @Test
    fun aReadAfterAWriteThatMetThePeersResetReadsAsReset() =
        withAcceptedRawPeer { accepted, peer ->
            peer.reset()
            writeUntilItFails(accepted)
            repeat(2) {
                val (bytes, end) = readUntilEnd(accepted)
                assertEquals(0, bytes.size)
                assertThePeersResetDuringAWrite(end, "the write met the reset, and read $it answered $end")
            }
        }

    /** What arrived before the reset is a part of the stream, never its whole: a read does not say the peer finished after it. */
    @Test
    fun aReadAfterDataAndAWriteThatMetThePeersResetNeverReadsAsFinished() =
        withAcceptedRawPeer { accepted, peer ->
            peer.write(PAYLOAD)
            peer.reset()
            writeUntilItFails(accepted)
            val (bytes, end) = readUntilEnd(accepted)
            assertTrue(PAYLOAD.copyOf(bytes.size).contentEquals(bytes), "read ${bytes.toList()}, not a prefix of the payload")
            assertThePeersResetDuringAWrite(end, "the write met the reset, and the read after ${bytes.size} bytes answered $end")
        }

    /** The peer finished and a read said so; a write that fails afterwards says nothing about what was read. */
    @Test
    fun aReadThatSawThePeersEndStillSaysSoAfterAFailedWrite() =
        withAcceptedRawPeer { accepted, peer ->
            peer.write(PAYLOAD)
            peer.close()
            val (bytes, end) = readUntilEnd(accepted)
            assertTrue(PAYLOAD.contentEquals(bytes), "read ${bytes.toList()}")
            assertEquals<Any>(End.PeerFinished, end)
            writeUntilItFails(accepted)
            assertEquals<Any>(End.PeerFinished, readUntilEnd(accepted).second, "the end is told once and stays")
        }

    /** [block], or a failure that says [what] did not come back: a test with two waits names the one that hung. */
    private suspend fun <T : Any> inTime(
        what: String,
        block: suspend () -> T,
    ): T = withTimeoutOrNull(10.seconds) { block() } ?: fail("$what did not end in 10 s")

    /** Our write waits for a peer that reads nothing; the peer resets: the write fails and the read, asked while it waited, is the reset. */
    @Test
    fun aReadWhileAWriteWaitsForThePeerReadsTheResetThatEndsBoth() =
        withAcceptedRawPeer { accepted, peer ->
            val writing = async(start = CoroutineStart.UNDISPATCHED) { accepted.write(moreThanTheSystemHolds()) }
            val reading = async(start = CoroutineStart.UNDISPATCHED) { readUntilEnd(accepted).second }
            peer.reset()
            val end = inTime("the read of the peer's reset") { reading.await() }
            assertThePeersResetDuringAWrite(end, "the read answered $end")
            inTime("the write after the peer's reset") { writing.await() }
        }

    /** The peer finishes and goes on not reading: the read's end does not wait for the write that waits for the peer. */
    @Test
    fun aReadWhileAWriteWaitsForThePeerReadsThePeersEndAtOnce() =
        onTheSystemsTcp {
            val server = PlatformTcpListener.allocate()
            val connections = server.bindLoopback()
            val first = CompletableDeferred<TcpConnection>()
            val accepting = launch { connections.collect { first.complete(it.asTestConnection()) } }
            val client =
                TcpConnection
                    .connect(
                        Dial(LOOPBACK_V4, server.port().number),
                        ClientTls.Plaintext,
                        config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                    ).orReturn { error("no connection: $it") }
            val accepted = withTimeout(5.seconds) { first.await() }
            try {
                val writing = async(start = CoroutineStart.UNDISPATCHED) { accepted.write(moreThanTheSystemHolds()) }
                client.closeWrite().orReturn { error("no FIN: $it") }
                assertEquals<Any>(End.PeerFinished, inTime("the read of the peer's end") { readUntilEnd(accepted) }.second)
                client.abort()
                inTime("the write after the peer's abort") { writing.await() }
                assertEquals<Any>(End.PeerFinished, readUntilEnd(accepted).second, "the end is told once and stays")
            } finally {
                client.closeInBackground()
                accepted.closeInBackground()
                server.close()
                accepting.cancel()
            }
        }

    /** Our end of the direction waits behind a write that waits for the peer: the peer's abort ends both. */
    @Test
    fun aHalfCloseBehindAWriteThatWaitsForThePeerEndsWithThePeersAbort() =
        onTheSystemsTcp {
            val server = PlatformTcpListener.allocate()
            val connections = server.bindLoopback()
            val first = CompletableDeferred<TcpConnection>()
            val accepting = launch { connections.collect { first.complete(it.asTestConnection()) } }
            val client =
                TcpConnection
                    .connect(
                        Dial(LOOPBACK_V4, server.port().number),
                        ClientTls.Plaintext,
                        config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                    ).orReturn { error("no connection: $it") }
            val accepted = withTimeout(5.seconds) { first.await() }
            try {
                val writing = async(start = CoroutineStart.UNDISPATCHED) { accepted.write(moreThanTheSystemHolds()) }
                client.closeWrite().orReturn { error("no FIN: $it") }
                assertEquals<Any>(End.PeerFinished, inTime("the read of the peer's end") { readUntilEnd(accepted) }.second)
                val halfClosing = async(start = CoroutineStart.UNDISPATCHED) { accepted.closeWrite() }
                client.abort()
                inTime("the write after the peer's abort") { writing.await() }
                inTime("the half-close after the peer's abort") { halfClosing.await() }
            } finally {
                client.closeInBackground()
                accepted.closeInBackground()
                server.close()
                accepting.cancel()
            }
        }

    @Test
    fun onTheInMemoryLinkAReadAfterAWriteThatMetTheResetReadsWhatArrivedThenReset() =
        runTest {
            val link = FakeTcpConnection()
            link.enqueue("part")
            link.reset()
            writeUntilItFails(link.connection)
            assertEquals("part", link.read(Deadline.UntilClosed) { readString() }.fold({ it }, { "$it" }))
            repeat(2) { assertEquals<Any>(LinkFailures.peerReset, readUntilEnd(link.connection).second) }
        }

    /** The same order with TLS on top, on the server's side: no close_notify came, so no read says the peer finished. */
    @Test
    fun underTlsAReadAfterAWriteThatMetThePeersResetIsNoCleanEnd() =
        onTheSystemsTcp {
            val taken = CompletableDeferred<Unit>()
            val ended = CompletableDeferred<Any>()
            withTlsServer(
                ReadEndsTruthfullyTests::class,
                handler = {
                    taken.complete(Unit)
                    writeUntilItFails(this)
                    ended.complete(readUntilEnd(this).second)
                },
            ) { port ->
                val client =
                    TcpConnection
                        .connect(
                            Dial(LOOPBACK_V4, port),
                            TlsConfig.Insecure,
                            config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                        ).orReturn { error("no connection: $it") }
                withTimeout(10.seconds) { taken.await() }
                client.abort()
                val end = withTimeout(20.seconds) { ended.await() }
                assertTrue(end is End && end !== End.PeerFinished, "the peer sent no close_notify, and the read answered $end")
            }
        }

    /** Writes until a write fails: the platform told a write how the connection ended, and no read asked. */
    private suspend fun writeUntilItFails(accepted: TcpConnection) =
        withTimeout(10.seconds) {
            while (accepted.write(bytesOf("x")).fold({ true }, { false })) yield()
        }

    private fun withAcceptedRawPeer(block: suspend CoroutineScope.(TcpConnection, RawTcpPeer) -> Unit) =
        onTheSystemsTcp {
            val server = PlatformTcpListener.allocate()
            val connections = server.bindLoopback()
            // Keep collecting: on some backends (Node) ending the accept flow's collection closes the
            // connections it accepted.
            val first = CompletableDeferred<TcpConnection>()
            val accepting = launch { connections.collect { first.complete(it.asTestConnection()) } }
            try {
                val peer = connectRawTcpPeer(server.port().number)
                val accepted = withTimeout(5.seconds) { first.await() }
                try {
                    block(accepted, peer)
                } finally {
                    accepted.closeInBackground()
                    // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
                    runCatching { peer.close() }
                }
            } finally {
                server.close()
                accepting.cancel()
            }
        }

    /** The operating system decides what each call is told, so these run on its sockets and on real time; none waits for a time to pass. */
    private fun onTheSystemsTcp(block: suspend CoroutineScope.() -> Unit) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (tcpAvailable()) block()
        }

    /** Reads until something other than data; the bytes read, and the [End] or failure it ended with. */
    private suspend fun readUntilEnd(socket: TcpConnection): Pair<ByteArray, Any> {
        var bytes = ByteArray(0)
        while (true) {
            val chunk = socket.read(Deadline.Within(5.seconds)) { copy() }.fold({ it }, { return bytes to it })
            bytes += chunk.readByteArray(chunk.remaining())
            chunk.freeNativeMemory()
        }
    }

    /** More than both ends' kernel buffers take, so a write of it waits for a peer that reads nothing. */
    private fun moreThanTheSystemHolds(): ReadBuffer =
        BufferFactory.Default.allocate(32.MiB).also {
            it.position(it.capacity)
            it.resetForRead()
        }

    private companion object {
        val PAYLOAD = byteArrayOf(0x48, 0x00, 0x65, 0x00, 0x6C, 0x00, 0x6C, 0x00, 0x6F, 0x00)
    }
}
