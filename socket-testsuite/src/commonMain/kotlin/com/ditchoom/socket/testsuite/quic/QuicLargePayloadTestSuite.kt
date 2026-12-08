package com.ditchoom.socket.testsuite.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.Gone
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.IncomingStreams
import com.ditchoom.socket.quic.NeverThis
import com.ditchoom.socket.quic.NotNow
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStreamLimit
import com.ditchoom.socket.quic.QuicTlsConfig
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.describe
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.quic.receive
import com.ditchoom.socket.quic.send
import com.ditchoom.socket.quic.trySend
import com.ditchoom.socket.quic.tuning.FlowControl
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Shared **large-payload / flow-control** integration suite. Transfers MB-scale data — single-stream and across
 * multiple interleaved streams — through a stream flow-control window deliberately set **smaller than the payload**,
 * so the transfer can only complete by cycling `MAX_STREAM_DATA`. Asserts every byte arrives intact and in order, and
 * that a stream whose last chunk and FIN arrive together still completes.
 *
 * **Shape.** A one-directional bulk transfer: the client writes the pattern and finishes each stream. The server reads
 * each stream to its FIN, verifying every byte equals `offset % 251` — a position-aware check that catches corruption,
 * reordering, and truncation — and reports `(count, ok)`.
 *
 * **Determinism.** Fixed payload sizes / stream counts and an exact per-byte check; the connection window is generous
 * so only the per-stream window cycles.
 */
abstract class QuicLargePayloadTestSuite {
    abstract fun testTlsConfig(): QuicTlsConfig

    /** Platform hook for skip-on-missing-native-lib (JVM converts `UnsatisfiedLinkError` to a skip). */
    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            verifyPeer = false,
            idleTimeout = IdleTimeout.After(30.seconds),
            flowControl =
                FlowControl(
                    initialMaxData = CONN_WINDOW,
                    initialMaxStreamDataBidiLocal = STREAM_WINDOW,
                    initialMaxStreamDataBidiRemote = STREAM_WINDOW,
                    initialMaxStreamDataUni = STREAM_WINDOW,
                ),
            incomingStreams = IncomingStreams.Accept(bidirectional = QuicStreamLimit(64u)),
        )

    /**
     * Which write path a transfer exercises. An enum rather than a flag so the `when` below stays exhaustive and neither
     * option is the silent default.
     */
    protected enum class WritePath {
        /**
         * This suite's own loop over [QuicSendStream.trySend] and [NotNow.WindowFull.awaitRoom]: an
         * *independent control* that the transport carries the bytes across a window boundary without depending on the
         * production write being correct.
         */
        Manual,

        /** [QuicSendStream.write], the production suspending write, which must resume across every window cycle itself. */
        Production,
    }

    @Test
    fun largePayloadTransfersIntactOnOneStream() =
        runQuicTest {
            wrapTestBody { transferAndVerify(streamCount = 1, perStreamBytes = SINGLE_PAYLOAD) }
        }

    /**
     * The same MB-scale transfer as [largePayloadTransfersIntactOnOneStream], driven through the **production**
     * [QuicSendStream.write] instead of this suite's own loop. The stream's window ([STREAM_WINDOW]) is smaller than the
     * payload ([SINGLE_PAYLOAD]), so the write can only return once it resumed across `MAX_STREAM_DATA` cycles; a write
     * that answered after one window would leave the server [STREAM_WINDOW] bytes short.
     */
    @Test
    fun largePayloadTransfersIntactThroughProductionWriteFully() =
        runQuicTest {
            wrapTestBody {
                transferAndVerify(streamCount = 1, perStreamBytes = SINGLE_PAYLOAD, writePath = WritePath.Production)
            }
        }

    @Test
    fun multipleInterleavedStreamsTransferIntact() =
        runQuicTest {
            wrapTestBody { transferAndVerify(streamCount = MULTI_STREAMS, perStreamBytes = MULTI_PER_STREAM) }
        }

    // ---- failure-only diagnostics ------------------------------------------------------------------

    /** Where a transfer is: each value is one of the places a stalled run can be parked. */
    private enum class TransferPhase { Binding, Connecting, Writing, AwaitingServerVerdict, Verified }

    /**
     * What a transfer had done when it stopped. Immutable; replaced whole through [MutableStateFlow.update]
     * (a CAS, no lock) so a reader on the timeout path sees one consistent picture.
     */
    private data class Progress(
        val phase: TransferPhase,
        val clientBytesWritten: Long,
        val serverBytesVerified: Long,
        /** When the last of the above changed: a run that is merely slow keeps moving this, a wedge does not. */
        val lastChange: TimeSource.Monotonic.ValueTimeMark,
    )

    private class TransferProgress {
        private val started = TimeSource.Monotonic.markNow()
        private val state = MutableStateFlow(Progress(TransferPhase.Binding, 0, 0, started))

        fun enter(phase: TransferPhase) = state.update { it.copy(phase = phase, lastChange = TimeSource.Monotonic.markNow()) }

        fun clientWrote(bytes: Int) =
            state.update {
                it.copy(clientBytesWritten = it.clientBytesWritten + bytes, lastChange = TimeSource.Monotonic.markNow())
            }

        fun serverVerified(bytes: Int) =
            state.update {
                it.copy(serverBytesVerified = it.serverBytesVerified + bytes, lastChange = TimeSource.Monotonic.markNow())
            }

        /** One line naming the parked state. Evaluated only when the run failed. */
        fun describe(): String {
            val p = state.value
            return "phase=${p.phase} clientBytesWritten=${p.clientBytesWritten} serverBytesVerified=${p.serverBytesVerified} " +
                "sinceLastProgress=${p.lastChange.elapsedNow()} sinceStart=${started.elapsedNow()} testTimeScale=${testTimeScale()}"
        }
    }

    // ---- orchestration -----------------------------------------------------------------------------

    private suspend fun transferAndVerify(
        streamCount: Int,
        perStreamBytes: Int,
        writePath: WritePath = WritePath.Manual,
    ) = coroutineScope {
        // Every stream carries the same pattern of the same length, so we just collect [streamCount].
        val results = Channel<Pair<Long, Boolean>>(capacity = streamCount)
        val progress = TransferProgress()

        withDiffDebug("largePayload streams=$streamCount perStreamBytes=$perStreamBytes path=$writePath", { progress.describe() }) {
            withListener(testTlsConfig(), options) { listener ->
                val serving =
                    launch {
                        listener.handleConnections { connection ->
                            connection.handleStreams { incoming -> results.send(receiveOf(incoming).verifyPattern(progress)) }
                        }
                    }
                try {
                    progress.enter(TransferPhase.Connecting)
                    withConnection("127.0.0.1", listener.port, options, timeout = 15.seconds) { connection ->
                        progress.enter(TransferPhase.Writing)
                        coroutineScope {
                            (0 until streamCount)
                                .map {
                                    async {
                                        connection
                                            .openSendStream { send ->
                                                send.writeAllPattern(perStreamBytes, writePath, progress)
                                                assertIs<StreamWrite.Written>(send.seam.writeEnd(), "the stream's FIN")
                                            }.orFail()
                                    }
                                }.awaitAll()
                        }

                        progress.enter(TransferPhase.AwaitingServerVerdict)
                        repeat(streamCount) {
                            val (count, ok) = results.receive()
                            assertEquals(
                                perStreamBytes.toLong(),
                                count,
                                "stream transfer truncated/overran ($count of $perStreamBytes bytes)",
                            )
                            assertTrue(ok, "stream payload corrupted or reordered")
                        }
                    }
                } finally {
                    serving.cancel()
                }
            }
            progress.enter(TransferPhase.Verified)
        }
    }

    // ---- helpers -----------------------------------------------------------------------------------

    /**
     * Server side: read to the peer's end, verifying every byte equals `offset % 251`. Returns (bytesReceived,
     * allMatched); a stream that ended any way but the peer's FIN is not matched.
     */
    private suspend fun QuicReceiveStream.verifyPattern(progress: TransferProgress): Pair<Long, Boolean> {
        var offset = 0L
        var ok = true
        val end =
            seam.readEach { chunk ->
                val bytes = chunk.remaining()
                repeat(bytes) {
                    if (chunk.readByte() != ((offset % 251).toByte())) ok = false
                    offset++
                }
                progress.serverVerified(bytes)
            }
        return offset to (ok && end == ScopedRead.End.PeerFinished)
    }

    private suspend fun QuicSendStream.writeAllPattern(
        total: Int,
        writePath: WritePath,
        progress: TransferProgress,
    ) {
        val buf = BufferFactory.deterministic().allocate(total)
        repeat(total) { buf.writeByte((it % 251).toByte()) }
        buf.resetForRead()
        try {
            when (writePath) {
                WritePath.Manual -> sendAll(buf, progress)
                WritePath.Production -> {
                    assertIs<StreamWrite.Written>(seam.write(buf, policy = WritePolicy.Bounded(15.seconds)))
                    progress.clientWrote(total)
                }
            }
        } finally {
            buf.freeIfNeeded()
        }
    }

    /**
     * Queues the whole buffer in [SEND_PIECE] pieces with [QuicSendStream.trySend], which takes a piece all or none and
     * never moves it; when the send queue is full, waits for room — no delay-poll: the wait resumes when the peer's
     * `MAX_STREAM_DATA` reopens it.
     */
    private suspend fun QuicSendStream.sendAll(
        buf: PlatformBuffer,
        progress: TransferProgress,
    ) {
        val total = buf.limit()
        var at = buf.position()
        while (at < total) {
            val piece = minOf(SEND_PIECE, total - at)
            buf.setLimit(at + piece)
            buf.position(at)
            when (val sent = seam.tryWriteValue(buf)) {
                StreamSend.Sent -> {
                    at += piece
                    progress.clientWrote(piece)
                }
                is NotNow.WindowFull ->
                    assertEquals<StreamRoom>(StreamRoom.Room, sent.awaitRoom(WritePolicy.Bounded(15.seconds)), "room in the send queue")
                NotNow.SenderBusy -> throw AssertionError("this stream has one sender, yet another call was sending")
                is NeverThis.TooLarge -> throw AssertionError("a piece of $piece B is never one value too large: $sent")
                is Gone.Over -> throw AssertionError("the stream ended with ${total - at} bytes unsent: $sent")
            }
        }
    }

    private companion object {
        private const val SINGLE_PAYLOAD = 1 * 1024 * 1024
        private const val SEND_PIECE = 16 * 1024
        private const val MULTI_STREAMS = 4
        private const val MULTI_PER_STREAM = 256 * 1024

        /** Per-stream window below the payload so the transfer must cycle MAX_STREAM_DATA. */
        private const val STREAM_WINDOW = 128L * 1024

        /** Generous so the connection window is never the bottleneck (avoids a load-sensitive livelock). */
        private const val CONN_WINDOW = 8L * 1024 * 1024
    }
}
