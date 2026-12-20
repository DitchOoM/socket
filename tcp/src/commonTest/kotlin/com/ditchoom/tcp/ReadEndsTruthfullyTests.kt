package com.ditchoom.tcp

import com.ditchoom.io.Deadline
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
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
     * and never [End.WeClosed] (this side did not close it).
     */
    @Test
    fun aHalfCloseAfterTheReadSawThePeersResetAnswersPeerReset() =
        withAcceptedRawPeer { accepted, peer ->
            peer.reset()
            val (_, end) = readUntilEnd(accepted)
            assertEquals(End.PeerReset::class, end::class, "a RST from the peer must read as Reset")
            assertHalfCloseAnswersPeerReset(accepted)
        }

    /** The same answer when no read has seen the RST yet: the half-close itself finds the connection reset. */
    @Test
    fun aHalfCloseBeforeAnyReadSawThePeersResetAnswersPeerReset() =
        withAcceptedRawPeer { accepted, peer ->
            peer.reset()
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
            accepted.close()
            val outcome = withTimeout(5.seconds) { parked.await() }
            val why = outcome.fold({ fail("a read cut short by this side's close returned $it") }, { it })
            assertTrue(why !== End.PeerFinished, "this side's close is not the peer's EOF: $why")
            assertEquals(LinkFailures.weClosed, why)
        }

    /** After this side's close, a read ends with this side's close instead of claiming the peer's EOF. */
    @Test
    fun aReadAfterThisSidesCloseEndsWithThisSidesCloseNotTheEnd() =
        withAcceptedRawPeer { accepted, _ ->
            accepted.close()
            val why = accepted.read(Deadline.Within(1.seconds)) { }.fold({ fail("a read after this side's close returned $it") }, { it })
            assertTrue(why !== End.PeerFinished, "$why")
            assertEquals(LinkFailures.weClosed, why)
        }

    private fun withAcceptedRawPeer(block: suspend kotlinx.coroutines.CoroutineScope.(TcpConnection, RawTcpPeer) -> Unit) =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val server = PlatformTcpListener.allocate()
            val connections = server.bindLoopback()
            // Keep collecting: on some backends (Node) ending the accept flow's collection closes the
            // connections it accepted.
            val first = CompletableDeferred<TcpConnection>()
            val accepting = launch { connections.collect { first.complete(it) } }
            try {
                val peer = connectRawTcpPeer(server.port().number)
                val accepted = withTimeout(5.seconds) { first.await() }
                try {
                    block(accepted, peer)
                } finally {
                    accepted.close()
                    runCatching { peer.close() }
                }
            } finally {
                server.close()
                accepting.cancel()
            }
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

    private companion object {
        val PAYLOAD = byteArrayOf(0x48, 0x00, 0x65, 0x00, 0x6C, 0x00, 0x6C, 0x00, 0x6F, 0x00)
    }
}
