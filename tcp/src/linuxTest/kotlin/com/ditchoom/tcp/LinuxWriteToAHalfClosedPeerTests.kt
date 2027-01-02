@file:OptIn(com.ditchoom.io.InternalIoApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.loop.uring.linux.io_uring_prep_nop
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A write that waits for a peer which has ended its own direction (a request, its FIN, and then a large answer read slowly) goes on until the
 * peer took all of it: with every byte in order, and ended by a deadline, a cancel, a close and the peer's abort as any other write.
 */
internal abstract class WriteToAHalfClosedPeerContract(
    private val engine: LinuxEngine,
) {
    @Test
    fun aWriteThatWaitsForAPeerThatFinishedArrivesWhole() =
        withPeer { client, peer ->
            peer.closeWrite().orReturn { error("no FIN: $it") }
            val write = async(Dispatchers.Default) { client.writeOrThrow(message(), Duration.INFINITE) }
            awaitParked(client)
            peer.assertReadsTheWholeMessage()
            write.await()
        }

    @Test
    fun aWriteThatWaitsForAPeerThatDidNotFinishArrivesWhole() =
        withPeer { client, peer ->
            val write = async(Dispatchers.Default) { client.writeOrThrow(message(), Duration.INFINITE) }
            awaitParked(client)
            peer.assertReadsTheWholeMessage()
            write.await()
        }

    @Test
    fun aPeerThatFinishesWhileTheWriteWaitsStillGetsAllOfIt() =
        withPeer { client, peer ->
            val write = async(Dispatchers.Default) { client.writeOrThrow(message(), Duration.INFINITE) }
            awaitParked(client)
            peer.closeWrite().orReturn { error("no FIN: $it") }
            awaitParked(client)
            peer.assertReadsTheWholeMessage()
            write.await()
        }

    @Test
    fun theAbortOfAPeerThatFinishedEndsTheWriteThatWaits() =
        withPeer { client, peer ->
            peer.closeWrite().orReturn { error("no FIN: $it") }
            val write = async(Dispatchers.Default) { runCatching { client.writeOrThrow(message(), Duration.INFINITE) } }
            awaitParked(client)
            assertTrue(write.isActive, "the write waits until the peer aborts")
            peer.abort()
            val failure = withTimeout(10.seconds) { write.await() }.exceptionOrNull()
            assertFailsWithFailure<TransportFailure.Closed> { throw checkNotNull(failure) { "a write to an aborted peer succeeded" } }
        }

    @Test
    fun theDeadlineOfAWriteToAPeerThatFinishedEndsIt() =
        withPeer { client, peer ->
            peer.closeWrite().orReturn { error("no FIN: $it") }
            assertFailsWithFailure<TransportFailure.Timeout.Write> {
                withContext(Dispatchers.Default) { client.writeOrThrow(message(), 300.milliseconds) }
            }
        }

    @Test
    fun aCancelledWriteToAPeerThatFinishedLeavesAndItsMessageArrivesWhole() =
        withPeer { client, peer ->
            peer.closeWrite().orReturn { error("no FIN: $it") }
            val write = launch(Dispatchers.Default) { client.writeOrThrow(message(), Duration.INFINITE) }
            awaitParked(client)
            withTimeout(10.seconds) { write.cancelAndJoin() }
            assertTrue(client.isOpen, "a cancel after the message started must not end the connection")
            peer.assertReadsTheWholeMessage()
        }

    @Test
    fun ourOwnCloseEndsAWriteThatWaitsForAPeerThatFinished() =
        withPeer { client, peer ->
            peer.closeWrite().orReturn { error("no FIN: $it") }
            val write = async(Dispatchers.Default) { runCatching { client.writeOrThrow(message(), Duration.INFINITE) } }
            awaitParked(client)
            client.abort()
            val failure = withTimeout(10.seconds) { write.await() }.exceptionOrNull()
            assertFailsWithFailure<TransportFailure.Closed> { throw checkNotNull(failure) { "a write on an aborted connection succeeded" } }
        }

    @Test
    fun aTlsWriteThatWaitsForAPeerThatFinishedArrivesWhole() = aTlsWriteWaits { }

    protected fun aTlsWriteWaits(meanwhile: suspend () -> Unit) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val finished = CompletableDeferred<Unit>()
            val mayRead = CompletableDeferred<Unit>()
            val got = CompletableDeferred<Unit>()
            withTlsServer(
                this@WriteToAHalfClosedPeerContract::class,
                handler = {
                    closeWrite().orReturn { error("no FIN: $it") }
                    finished.complete(Unit)
                    mayRead.await()
                    assertReadsTheWholeMessage()
                    got.complete(Unit)
                },
            ) { port ->
                val config = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)
                val client = engine.client(TcpConfig.client(config, tls = TlsConfig.Insecure))
                client.open(Dial("127.0.0.1", port))
                try {
                    withTimeout(10.seconds) { finished.await() }
                    val write = async(Dispatchers.Default) { client.writeOrThrow(message(), Duration.INFINITE) }
                    awaitParked(client)
                    meanwhile()
                    mayRead.complete(Unit)
                    withTimeout(30.seconds) { got.await() }
                    write.await()
                } finally {
                    client.close()
                }
            }
        }

    /** A client whose writes park, and the accepted end, which reads nothing until it is told to. */
    protected fun withPeer(block: suspend CoroutineScope.(client: TcpEngine, peer: TcpEngine) -> Unit) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            val server = engine.listener()
            val accepted = server.bindLoopback()
            val first = CompletableDeferred<TcpEngine>()
            val accepting =
                launch(Dispatchers.Default) {
                    accepted.collect {
                        first.complete(it)
                        awaitCancellation()
                    }
                }
            val client = engine.client()
            try {
                client.open(Dial("127.0.0.1", server.port().number))
                val peer = withTimeout(10.seconds) { first.await() }
                try {
                    block(client, peer)
                } finally {
                    peer.close()
                }
            } finally {
                client.abort()
                server.close()
                accepting.cancel()
            }
        }

    /** Until a write of [client] waits and stays there, which the peer, that reads nothing, does not end. */
    protected abstract suspend fun awaitParked(client: TcpEngine)

    protected suspend fun TcpConnection.assertReadsTheWholeMessage() = engine.assertReadsTheWholeMessage()

    protected suspend fun TcpEngine.assertReadsTheWholeMessage() =
        withContext(Dispatchers.Default) {
            var at = 0
            while (at < SIZE) {
                val chunk = readBuffer(10.seconds)
                while (chunk.hasRemaining()) {
                    val value = chunk.readByte()
                    check(value == valueAt(at)) { "byte $at is $value" }
                    at++
                }
                chunk.freeIfNeeded()
            }
            assertEquals(SIZE, at)
        }

    protected fun message(): PlatformBuffer =
        BufferFactory.deterministic().allocate(SIZE.bytes).also {
            for (i in 0 until SIZE) it.writeByte(valueAt(i))
            it.resetForRead()
        }

    /** A period no power of two shares, so a lost, repeated or moved piece shows. */
    private fun valueAt(index: Int): Byte = (index % 251).toByte()

    private companion object {
        /** More than both ends' kernel buffers take while the peer reads nothing. */
        const val SIZE = 8 * 1024 * 1024
    }
}

internal class EpollWriteToAHalfClosedPeerTests : WriteToAHalfClosedPeerContract(LinuxEngine.Epoll) {
    /** The kernel takes no more of it: the write that has more waits for the loop to say it does, or is about to. */
    override suspend fun awaitParked(client: TcpEngine) = withTimeout(20.seconds) { while (client.takesMoreNow()) yield() }
}

internal class LinuxWriteToAHalfClosedPeerTests : WriteToAHalfClosedPeerContract(LinuxEngine.Ring) {
    override suspend fun awaitParked(client: TcpEngine) = awaitParkedOnTheRing(client)

    @Test
    fun aWriteThatWaitsForAPeerThatFinishedSubmitsNothingMeanwhile() =
        withPeer { client, peer ->
            peer.closeWrite().orReturn { error("no FIN: $it") }
            val write = async(Dispatchers.Default) { client.writeOrThrow(message(), Duration.INFINITE) }
            awaitParkedOnTheRing(client, "POLL_ADD")
            assertNothingIsSubmitted()
            peer.assertReadsTheWholeMessage()
            write.await()
        }

    /** The same under TLS, whose writes wait on their own. */
    @Test
    fun aTlsWriteThatWaitsForAPeerThatFinishedSubmitsNothingMeanwhile() = aTlsWriteWaits { assertNothingIsSubmitted() }

    /**
     * Until a write waits in the ring and stays there: the ring holds the same operation, one of [kinds], at three looks in a row, with an
     * operation of our own through the ring between them, and the kernel has nothing in flight on [client]'s send side and no room
     * ([sendSideIsStill]). The peer reads nothing, so only the send's own way to its wait still changes it, and the room that its
     * delayed acknowledgements free in turns: a write over TLS takes each of them, and polls again, as it must. Looks alone would
     * count that as parked and the next room as a write that does not wait.
     */
    private suspend fun awaitParkedOnTheRing(
        client: TcpEngine,
        vararg kinds: String = arrayOf("SENDMSG", "POLL_ADD"),
    ) = withTimeout(20.seconds) {
        var last = ""
        var same = 0
        while (same < 3) {
            val held = held(kinds)
            same = if (held.isNotEmpty() && held == last && client.sendSideIsStill()) same + 1 else 0
            last = held
            IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) }
        }
    }

    /** The writes' operations the ring holds now, by their number. */
    private suspend fun held(kinds: Array<out String>): String =
        withContext(Dispatchers.Default) {
            IoUringManager
                .diagnosticSnapshot()
                .lines()
                .filter { line -> kinds.any { "op=$it" in line } }
                .joinToString { it.substringBefore(" fd=") }
        }

    /** While [NOPS] operations of our own go round the ring one after another, nobody else submits any. */
    private suspend fun assertNothingIsSubmitted() {
        val before = submitted()
        repeat(NOPS) { IoUringManager.submitAndWait { sqe, _ -> io_uring_prep_nop(sqe) } }
        assertEquals(before + NOPS, submitted(), "a write that waits put operations on the ring")
    }

    private suspend fun submitted(): Long =
        withContext(Dispatchers.Default) {
            val snapshot = IoUringManager.diagnosticSnapshot()
            checkNotNull(Regex("""submissionsIssued=(\d+)""").find(snapshot)) { snapshot }.groupValues[1].toLong()
        }

    private companion object {
        const val NOPS = 200
    }
}
