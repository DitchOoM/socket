package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.WriteResult
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStreamAbort
import com.ditchoom.quic.QuicStreamException
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How a write ends, on a real core client and server on virtual time: an empty write returns at once and sends nothing,
 * and a write on a stream the peer stopped fails with that stream's STOP_SENDING code while the connection and its other
 * streams carry on.
 */
class CoreStreamWriteEndsVirtualTests {
    private val options =
        QuicOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withPeerVerification(PeerVerification.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    @Test
    fun anEmptyWriteReturnsZeroAtOnceAndNeitherSendsNorFinishesTheStream() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept()
            val stream = pair.client.connection.openStream()
            var wrote: WriteResult? = null
            val asked = pair.now()
            launch {
                val empty = BufferPool.io.allocate(0.bytes).also { it.resetForRead() }
                wrote = stream.writeAvailable(empty, 1.hours)
                empty.freeNativeMemory()
            }
            pair.runUntil { wrote != null }
            assertSame(WriteResult.NothingToWrite, wrote)
            assertTrue(pair.now() == asked, "an empty write took no virtual time: ${pair.now() - asked} ns")

            // Nothing of it reached the peer: the stream is still open, and what is written next arrives alone.
            launch { stream.writeAvailableAndFree(bytes(3), 1.hours) }
            var got = -1
            launch {
                val peer = server.acceptStream()
                val read = peer.read(1.hours)
                got = read.bufferOrNull()?.remaining() ?: -2
                read.bufferOrNull()?.freeIfNeeded()
            }
            pair.runUntil { got != -1 }
            assertEquals(3, got, "the three bytes written after the empty write, and no end before them")
        }

    @Test
    fun aWriteOnAStreamThePeerStoppedFailsWithThePeersCodeAndTheConnectionStaysUsable() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept()
            val client = pair.client.connection
            val stopped = client.openStream()
            written(pair, stopped)
            val incoming = assertIs<IncomingStream.Bidirectional>(opened(pair) { server.halves.accept() })
            assertEquals(Stopping.Now, incoming.stream.receive.stop(CODE))

            var failure: Throwable? = null
            launch { failure = runCatching { while (true) stopped.writeAvailableAndFree(bytes(64), 1.hours) }.exceptionOrNull() }
            pair.runUntil { failure != null }
            val error = assertIs<QuicStreamException>(failure, "a stopped stream is not a closed connection: $failure")
            assertEquals(stopped.streamId, error.streamId, "the failure names the affected stream")
            assertEquals(QuicStreamAbort.StopSending(CODE), error.abort)
            assertEquals(CODE, error.abort.applicationErrorCode)
            assertTrue((failure as Any) !is QuicCloseException)

            // A different stream of the same connection still goes through.
            val healthy = client.openStream()
            written(pair, healthy)
            var got = -1
            launch {
                val peer = server.acceptStream()
                val read = peer.read(1.hours)
                got = read.bufferOrNull()?.remaining() ?: -2
                read.bufferOrNull()?.freeIfNeeded()
            }
            pair.runUntil { got != -1 }
            assertEquals(1, got, "the connection carried another stream after one was stopped")
            assertIs<EdgeEnd.Open>(client.end())
        }

    /** Runs [open] to its answer, passing the pair's loops meanwhile. */
    private suspend fun <S : Any> CoroutineScope.opened(
        pair: VirtualPair,
        open: suspend () -> S,
    ): S {
        var made: S? = null
        launch { made = open() }
        pair.runUntil { made != null }
        return checkNotNull(made)
    }

    /** One byte written on [stream], so the peer learns of it. */
    private suspend fun CoroutineScope.written(
        pair: VirtualPair,
        stream: com.ditchoom.quic.quiche.QuicByteStream,
    ) {
        var done = false
        launch {
            stream.writeAvailableAndFree(bytes(1), 1.hours)
            done = true
        }
        pair.runUntil { done }
        pair.runFor(100.milliseconds)
    }

    private fun bytes(size: Int): PlatformBuffer =
        BufferPool.io.allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        val CODE = QuicAppErrorCode(0x10c)
    }
}
