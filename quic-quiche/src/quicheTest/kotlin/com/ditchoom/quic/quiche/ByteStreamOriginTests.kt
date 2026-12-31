package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.freeIfData
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The read gate of a [ByteStreamOrigin.Early] stream, against a scripted confirmation. */
class ByteStreamOriginTests {
    /** A stream over an in-memory pair whose peer has already written "hi", gated by [confirmation]. */
    private suspend fun stream(origin: (CompletableDeferred<Unit>) -> ByteStreamOrigin): Pair<QuicByteStream, CompletableDeferred<Unit>> {
        val (local, peer) = MemoryByteStreams.createPair(TransportConfig.Default.leaked().withBufferFactory(BufferFactory.Default))
        peer.writeAvailable(hi())
        val confirmation = CompletableDeferred<Unit>()
        return QuicByteStream(QuicStreamId(0), local, origin(confirmation)) to confirmation
    }

    private fun early(confirmation: CompletableDeferred<Unit>) = ByteStreamOrigin.Early { confirmation.await() }

    private fun hi() =
        BufferFactory.Default.allocate(2.bytes).also {
            it.writeBytes("hi".encodeToByteArray())
            it.resetForRead()
        }

    private fun Outcome<ReadBuffer, Failure>.release() {
        freeIfData()
    }

    @Test
    fun aConfirmedStreamReadsAtOnceAndMarkingItReplaySafeChangesNothing() =
        recordedTest {
            val (stream, _) = stream { ByteStreamOrigin.Confirmed }
            stream.markReplaySafe()
            assertIs<ReadBuffer>(stream.read(5.seconds).also { it.release() }.bufferOrNull())
            assertSame(ByteStreamOrigin.Confirmed, stream.origin)
        }

    @Test
    fun anEarlyStreamsReadWaitsForConfirmation() =
        recordedTest {
            val (stream, confirmation) = stream(::early)
            val read = async { stream.read(5.seconds) }
            runCurrent()
            assertFalse(read.isCompleted, "the read handed over early bytes before the handshake was confirmed")
            confirmation.complete(Unit)
            assertIs<ReadBuffer>(read.await().also { it.release() }.bufferOrNull())
        }

    @Test
    fun markingAWaitingReadReplaySafeReleasesIt() =
        recordedTest {
            val (stream, _) = stream(::early)
            val read = async { stream.read(5.seconds) }
            runCurrent()
            assertFalse(read.isCompleted)
            stream.markReplaySafe()
            assertIs<ReadBuffer>(read.await().also { it.release() }.bufferOrNull(), "the waiting read proceeds without confirmation")
        }

    @Test
    fun aHandshakeThatFailsFailsTheWaitingReadWithTheClose() =
        recordedTest {
            val close = QuicCloseException(QuicConnectionEnd.Network.Gone.NoNetwork, QuicCloseCircumstance.HandshakeFailed)
            val (stream, _) = stream { ByteStreamOrigin.Early { throw close } }
            val thrown = assertFailsWith<QuicCloseException> { stream.read(5.seconds) }
            assertEquals(close.end, thrown.end)
        }

    @Test
    fun aStreamMarkedBeforeReadingNeverWaits() =
        recordedTest {
            val (stream, confirmation) = stream(::early)
            stream.markReplaySafe()
            assertIs<ReadBuffer>(stream.read(5.seconds).also { it.release() }.bufferOrNull())
            assertTrue(!confirmation.isCompleted)
        }
}
