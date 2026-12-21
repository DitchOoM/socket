@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Trailers
import com.ditchoom.http.h3.CriticalStreamType
import com.ditchoom.http.h3.Disposition
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeSend
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.HandwrittenHttp3FrameCodec
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamId
import com.ditchoom.http.h3.Http3StreamType
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.OpenCriticalStream
import com.ditchoom.http.h3.OwnedStream
import com.ditchoom.http.h3.PeerConnectionGone
import com.ditchoom.http.h3.PeerSees
import com.ditchoom.http.h3.QpackDecoderDriver
import com.ditchoom.http.h3.QpackDecoderInstruction
import com.ditchoom.http.h3.QpackDecoderInstructionCodec
import com.ditchoom.http.h3.QpackEncoderInstruction
import com.ditchoom.http.h3.QpackEncoderInstructionCodec
import com.ditchoom.http.h3.QpackFieldSectionCodec
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.SilentThenSpeakingStream
import com.ditchoom.http.h3.StalledStream
import com.ditchoom.http.h3.StreamEnding
import com.ditchoom.http.h3.TrackingBuffers
import com.ditchoom.http.h3.bootstrapClient
import com.ditchoom.http.h3.outstandingIn
import com.ditchoom.http.h3.pairs
import com.ditchoom.http.h3.peerStream
import com.ditchoom.http.h3.server.Http3ServerPush
import com.ditchoom.http.h3.webtransport.read
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.io.retainAll
import com.ditchoom.io.testkit.buffer
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.handleStreams
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Scripted-stream unit tests for [Http3Connection.bootstrap] (RFC 9114 §3.2/§6.2/§7.2.4): the
 * client's control/QPACK uni-stream setup and the peer-stream router that resolves SETTINGS.
 * Every test double's reads are finite, so the router completes on its own and the enclosing
 * [coroutineScope] joins it — no manual teardown. Live H3 is covered by a gated interop test.
 */
class Http3ConnectionTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    // --- bytes helpers ------------------------------------------------------

    private fun frameBytes(frame: Http3Frame): List<Int> {
        val buf = FixtureBuffers.allocate(256.bytes)
        HandwrittenHttp3FrameCodec.encode(buf, frame, EncodeContext.Empty)
        buf.resetForRead()
        return (0 until buf.remaining()).map { buf.readByte().toInt() and 0xFF }
    }

    private fun clientSettings() =
        Http3Frame.Settings(
            listOf(
                Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L),
                Http3Setting(Http3SettingId.QPACK_BLOCKED_STREAMS, 0L),
            ),
        )

    private fun dataChunk(bytes: List<Int>): Outcome<ReadBuffer> {
        val buf = FixtureBuffers.allocate((bytes.size.coerceAtLeast(1)).bytes)
        for (b in bytes) buf.writeByte(b.toByte())
        buf.resetForRead()
        return Outcome.ok(buf)
    }

    /**
     * A peer control stream: type prefix 0x00, then [settings], then [endsWith] — by default the
     * connection going away under it, the only way a conformant peer's control stream ends.
     */
    private fun peerControlStream(
        settings: Http3Frame.Settings,
        endsWith: StreamEnding = StreamEnding.ConnectionGone(),
    ): QuicIncomingStream =
        peerStream(
            3, // server-initiated unidirectional
            RecordingByteStream(listOf(dataChunk(listOf(Http3StreamType.CONTROL.toInt()) + frameBytes(settings))), endsWith),
        )

    // --- test doubles -------------------------------------------------------

    /** One sending call on a [RecordingByteStream]. */
    private sealed interface Sent {
        data class Bytes(
            val count: Int,
        ) : Sent

        data class BytesAndFin(
            val count: Int,
        ) : Sent

        data object Fin : Sent
    }

    /** A [OwnedStream] that records everything written, replays a scripted read sequence, then [endsWith]. */
    private class RecordingByteStream(
        readScript: List<Outcome<ReadBuffer>> = emptyList(),
        private val endsWith: StreamEnding = StreamEnding.PeerFin,
    ) : OwnedStream,
        PeerSees {
        val written = mutableListOf<Int>()

        /** Each call that sent something, in order. */
        val sends = mutableListOf<Sent>()
        private val reads = ArrayDeque(readScript)
        var closed = false
            private set

        /** The application error code from a [reset], or null if the stream was never reset. */
        var resetCode: Long? = null
            private set

        /** The application error code of the endpoint's STOP_SENDING, or null if it never stopped reading. */
        var stopCode: Long? = null
            private set

        override val isOpen: Boolean get() = !closed
        override val readPolicy: Deadline = Deadline.Within(15.seconds)
        override val writePolicy: Deadline = Deadline.Within(15.seconds)

        override suspend fun read(deadline: Duration): Outcome<ReadBuffer> = reads.removeFirstOrNull() ?: endsWith.read()

        override suspend fun writeAvailable(
            buffer: ReadBuffer,
            deadline: Duration,
        ): WriteResult {
            val n = buffer.remaining()
            repeat(n) { written += buffer.readByte().toInt() and 0xFF }
            sends += Sent.Bytes(n)
            return WriteResult.Wrote.of(n, 0)
        }

        override fun written(
            bytes: ReadBuffer,
            fin: Boolean,
        ) {
            val n = bytes.remaining()
            repeat(n) { written += bytes.readByte().toInt() and 0xFF }
            sends += if (fin) Sent.BytesAndFin(n) else Sent.Bytes(n)
        }

        override fun finished() {
            sends += Sent.Fin
        }

        override suspend fun close() {
            closed = true
        }

        override fun reset(code: Long) {
            resetCode = code
            closed = true
        }

        override fun stopped(code: Long) {
            stopCode = code
        }
    }

    /** The three client uni streams [bootstrap] opens, with recording delegates exposed. */
    private class ClientStreams {
        val control = RecordingByteStream()
        val qpackEncoder = RecordingByteStream()
        val qpackDecoder = RecordingByteStream()

        fun outgoing(): ArrayDeque<QuicSendStream> =
            ArrayDeque<QuicSendStream>(
                listOf(
                    FakeSend(2, control),
                    FakeSend(6, qpackEncoder),
                    FakeSend(10, qpackDecoder),
                ),
            )
    }

    /**
     * **A peer QPACK encoder stream that goes quiet must not kill the pump (#472).**
     *
     * The peer's encoder stream is idle by design between header-block insertions, but the pump armed
     * `config.readPolicy.toDuration()` on every read — [TransportConfig]'s default
     * `Deadline.Within(15.seconds)`. `QuicheDriver` implements that as `withTimeout`, which raises
     * `TimeoutCancellationException`; that **is** a `CancellationException`, so `readCriticalQpackStream`
     * took its rethrow arm, and a `launch` child completing with a cancellation is *cancelled, not
     * failed* — the parent is never told. The pump exited, nothing logged, the connection stayed
     * "healthy", and every later encoder instruction was silently never applied until a HEADERS block
     * referencing an un-inserted entry failed to decode, presenting as the peer sending garbage.
     *
     * The witness is external and never reads the pump: applying an insert makes [QpackDecoderDriver] report
     * an Insert Count Increment on **our** decoder stream (§4.4.3), so the bytes the client wrote there
     * say whether the instruction after the silence was applied. [SilentThenSpeakingStream] enforces the
     * deadline the way the real QUIC leaf does, rather than ignoring it as [RecordingByteStream] would.
     *
     * The peer control stream already read with no deadline; only the two QPACK pumps armed one.
     */
    @Test
    fun aSilentPeerEncoderStreamStillAppliesTheNextInstruction() =
        recordedTest {
            val client = ClientStreams()
            val insert = QpackEncoderInstruction.InsertWithLiteralName("x-after-silence", "applied")
            val peerEncoder =
                peerStream(
                    7,
                    SilentThenSpeakingStream(
                        first = listOf(Http3StreamType.QPACK_ENCODER.toInt()) + encoderBytes(QpackEncoderInstruction.SetCapacity(4096)),
                        // Longer than the 15s default, so the pre-#472 deadline expires inside the silence.
                        silence = 20.seconds,
                        afterSilence = encoderBytes(insert),
                        endsWith = StreamEnding.ConnectionGone(),
                    ),
                )
            val scope =
                FakeQuicConnection(
                    client.outgoing(),
                    incoming = listOf(peerEncoder, peerControlStream(clientSettings())),
                )

            val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
            connection.peerSettings()
            testScheduler.advanceUntilIdle()

            assertEquals(
                listOf(Http3StreamType.QPACK_DECODER.toInt()),
                client.qpackDecoder.written.take(1),
                "sanity: the decoder stream starts with its type prefix",
            )
            assertTrue(
                client.qpackDecoder.written.size > 1,
                "the peer's encoder stream went quiet for ${20.seconds} — longer than the default " +
                    "15s read deadline — and then inserted an entry. Applying it must emit an Insert " +
                    "Count Increment on our decoder stream (RFC 9204 §4.4.3), but the decoder stream " +
                    "holds only its type prefix, so the instruction was never applied: the pump died " +
                    "in the silence and took the decoder's dynamic table out of sync with the peer's " +
                    "(#472). Nothing threw, and connectionError is ${connection.connectionError}.",
            )
        }

    @Test
    fun ourOwnBugOnTheControlStreamIsNoPeerViolation_itClosesWithInternalErrorAndIsThrown() =
        recordedTest {
            val client = ClientStreams()
            val bug = IllegalStateException("a control-stream buffer read after it was released")
            val settings = dataChunk(frameBytes(clientSettings())).buffer()
            val control =
                peerStream(
                    3,
                    RecordingByteStream(
                        listOf(dataChunk(listOf(Http3StreamType.CONTROL.toInt())), Outcome.ok(Planted(settings, bug))),
                        StreamEnding.ConnectionGone(),
                    ),
                )
            val fake = FakeQuicConnection(client.outgoing(), incoming = listOf(control))
            var connection: Http3Connection? = null
            val thrown =
                runCatching {
                    coroutineScope {
                        connection = bootstrapClient(this, fake, TransportConfig.Default.leaked())
                        connection!!.peerSettings()
                    }
                }.exceptionOrNull()
            // The bug itself (coroutines may hand the runner a stack-trace-recovered copy of it, caused by it).
            assertIs<IllegalStateException>(thrown, "the bug, never a violation wrapping it")
            assertTrue(thrown === bug || thrown.cause === bug, "the bug, to whoever runs the connection: $thrown")
            assertNull(connection!!.connectionError, "the peer broke nothing")
            assertEquals(Http3ErrorCode.INTERNAL_ERROR, fake.closeErrorCode.await())
        }

    /** Bytes whose reads throw [bug] once a frame codec moves through them: a use-after-release on our side. */
    private class Planted(
        inner: ReadBuffer,
        private val bug: Throwable,
    ) : ReadBuffer by inner {
        override fun readByte(): Byte = throw bug

        override fun position(newPosition: Int): Unit = throw bug
    }

    /** Encodes one QPACK encoder instruction to the bytes a peer would put on the wire. */
    private fun encoderBytes(instruction: QpackEncoderInstruction): List<Int> {
        val buf = FixtureBuffers.allocate(256.bytes)
        QpackEncoderInstructionCodec.encode(buf, instruction)
        buf.resetForRead()
        return (0 until buf.remaining()).map { buf.readByte().toInt() and 0xFF }
    }

    // --- #477: a router child's read deadline is a per-stream failure, not a cancellation ----------

    /** A 200 response with no body: HEADERS(:status 200) then end-of-stream. */
    private fun okResponseBytes(): List<Int> =
        frameBytes(Http3Frame.Headers(encodedFieldSection(listOf(QpackHeaderField(":status", "200")))))

    /**
     * **A push stream that stalls before its Push ID is abandoned by name (#477).**
     *
     * `handlePushStream` reads the Push ID under the deadline. Its own `catch (e: CancellationException)
     * { throw e }` arm claimed the `TimeoutCancellationException` ahead of the `Throwable` arm that names
     * push failures, `route()` had no arm for it either, and so the child died as "cancelled": a bare
     * close, and — the Push ID never having arrived — no push to fail. RFC 9114 §4.6 has the client abort
     * reading a push stream it gives up on with `H3_REQUEST_CANCELLED`, so the server stops committing
     * data to it; that reset is the witness here.
     */
    @Test
    fun aStalledPushStreamIsAbandonedByName_andTheConnectionSurvives() =
        recordedTest {
            val peerPush = StalledStream(prefix = listOf(Http3StreamType.PUSH.toInt())) // the type, then silence
            val response = RecordingByteStream(listOf(dataChunk(okResponseBytes()), Outcome.failed(End.PeerFinished)))
            val scope =
                FakeQuicConnection(
                    ClientStreams().outgoing(),
                    incoming = listOf(peerStream(11, peerPush), peerControlStream(clientSettings())),
                    bidi = ArrayDeque(listOf(FakeStream(0, response))),
                )

            val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked(), maxPushId = 8)
            connection.peerSettings()
            testScheduler.advanceUntilIdle() // runs the stalled Push ID read out past its 15s deadline

            assertEquals(
                Disposition.Reset(Http3ErrorCode.REQUEST_CANCELLED),
                peerPush.disposition,
                "push stream 11 sent its type byte and then nothing for longer than the default 15s read " +
                    "deadline. RFC 9114 §4.6: abort reading it with H3_REQUEST_CANCELLED so the server " +
                    "stops committing data. A bare close is what a *cancelled* router leaves — the " +
                    "deadline was mistaken for cancellation (#477), the peer's half is still open, and no " +
                    "error went anywhere. connectionError=${connection.connectionError}",
            )
            assertNull(connection.connectionError, "one stalled push stream must not become a connection error")
            val ok = connection.request(Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/")))
            assertEquals(200, ok.status.code, "the connection must still serve a request after abandoning the stalled push stream")
            ok.close()
        }

    /**
     * **A push stream that stalls after its Push ID fails the promised response by name (#477).**
     *
     * One read further along the same path: the Push ID arrived, so a push entry exists and the server's
     * PUSH_PROMISE has handed the caller an [Http3ServerPush] — then the response HEADERS never come. This
     * is the acceptance criterion's "the pushed response never arrives with no error anywhere": before
     * the fix [Http3ServerPush.response] waited forever. It must instead fail with a typed
     * [Http3Violation.PeerStreamDeadlineExpired] naming the stream, and the stream is reset like the others.
     */
    @Test
    fun aPushStreamStallingAfterItsPushIdFailsThePromisedResponseByName() =
        recordedTest {
            val pushId = 2L
            val peerPush = StalledStream(prefix = listOf(Http3StreamType.PUSH.toInt(), pushId.toInt())) // type + Push ID, then silence
            val promise =
                Http3Frame.PushPromise(
                    pushId,
                    encodedFieldSection(
                        listOf(
                            QpackHeaderField(":method", "GET"),
                            QpackHeaderField(":scheme", "https"),
                            QpackHeaderField(":authority", "h.test"),
                            QpackHeaderField(":path", "/pushed"),
                        ),
                    ),
                )
            val response = RecordingByteStream(listOf(dataChunk(frameBytes(promise) + okResponseBytes()), Outcome.failed(End.PeerFinished)))
            val scope =
                FakeQuicConnection(
                    ClientStreams().outgoing(),
                    incoming = listOf(peerStream(11, peerPush), peerControlStream(clientSettings())),
                    bidi = ArrayDeque(listOf(FakeStream(0, response))),
                )

            val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked(), maxPushId = 8)
            connection.request(Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/"))).close()
            val push = connection.pushes.first()
            assertEquals(pushId, push.pushId, "sanity: the PUSH_PROMISE on the request stream was surfaced")

            val failure =
                try {
                    val unexpected = withTimeout(60.seconds) { push.response() }
                    fail("push $pushId completed with a response (status ${unexpected.status}) though its stream never sent HEADERS")
                } catch (e: TimeoutCancellationException) {
                    fail(
                        "push $pushId's stream sent its Push ID and then nothing for 60s of virtual time — four times " +
                            "the 15s read deadline — yet response() is still waiting. The deadline killed the router " +
                            "child as a cancellation instead of failing this push (#477); the stream's disposition " +
                            "is ${peerPush.disposition}, connectionError=${connection.connectionError}",
                    )
                } catch (e: Http3StreamException) {
                    e
                }
            val violation =
                assertIs<Http3Violation.PeerStreamDeadlineExpired>(
                    failure.violation,
                    "the push must fail by the deadline's name, not ${failure.violation}",
                )
            assertEquals(Http3StreamId(11), violation.streamId, "the violation must name the stalled push stream")
            assertEquals(15.seconds, violation.deadline, "the violation must carry the deadline that expired")
            assertEquals(Http3ErrorCode.REQUEST_CANCELLED, failure.errorCode)
            assertEquals(
                Disposition.Reset(Http3ErrorCode.REQUEST_CANCELLED),
                peerPush.disposition,
                "the stalled push stream must also be reset for the peer (RFC 9114 §4.6), not merely closed",
            )
            assertNull(connection.connectionError, "one stalled push stream must not become a connection error")
        }

    /**
     * The control for the three above: a **genuinely** cancelled router leaves a stalled stream with a bare
     * close and no name. That is what makes the reset the deadline's alone — a fix that caught
     * `CancellationException` wholesale (the ordering trap #472 documents, from the other side) would
     * report cancellation as a deadline and fail here.
     */
    @Test
    fun aCancelledRouterClosesAStalledStreamWithoutNamingIt() =
        recordedTest {
            val peerBidi = StalledStream(prefix = emptyList())
            val connectionJob =
                launch {
                    coroutineScope {
                        val scope =
                            FakeQuicConnection(
                                ClientStreams().outgoing(),
                                incoming = listOf(peerStream(11, peerBidi)),
                            )
                        bootstrapClient(this, scope, TransportConfig.Default.leaked())
                        // coroutineScope now waits on the router, which waits on the stalled peek.
                    }
                }
            testScheduler.advanceTimeBy(1.seconds) // the peek is parked on the stall, well inside its 15s deadline
            assertEquals(Disposition.Open, peerBidi.disposition, "sanity: nothing has happened to the stream yet")

            connectionJob.cancelAndJoin()

            assertEquals(
                Disposition.Closed,
                peerBidi.disposition,
                "a cancelled router must leave the stalled stream with a bare close: cancellation is not a " +
                    "deadline, and resetting it with H3_REQUEST_CANCELLED would be the #477 confusion in reverse",
            )
        }

    /**
     * The harder control: a **parent** `withTimeout` cancels every child *with its own*
     * `TimeoutCancellationException` (`JobSupport.getChildJobCancellationCause` passes a
     * `CancellationException` root cause through unchanged), so inside the router child the exception
     * that surfaces from the parked read is indistinguishable **by type** from a read deadline. Only the
     * job tells them apart — a read deadline leaves the child active, a cancellation does not — and a fix
     * keyed on the type alone would reset this stream and report a teardown as a stall.
     */
    @Test
    fun aParentDeadlineCancellingTheRouterIsNotAStreamDeadline() =
        recordedTest {
            val peerBidi = StalledStream(prefix = emptyList())
            try {
                withTimeout(1.seconds) {
                    val scope =
                        FakeQuicConnection(
                            ClientStreams().outgoing(),
                            incoming = listOf(peerStream(11, peerBidi)),
                        )
                    bootstrapClient(this, scope, TransportConfig.Default.leaked())
                    // withTimeout's scope waits on its children: the router, parked on the stalled peek.
                }
                fail("withTimeout(1s) around a router parked on a stalled peer stream must expire, not return")
            } catch (e: TimeoutCancellationException) {
                // The parent's deadline — the one that is supposed to fire here.
            }

            assertEquals(
                Disposition.Closed,
                peerBidi.disposition,
                "the router was cancelled by a parent withTimeout(1s), well inside the stream's own 15s read " +
                    "deadline, and its child received that parent's TimeoutCancellationException. A reset with " +
                    "H3_REQUEST_CANCELLED here means the fix keyed on the exception's type and reported a " +
                    "cancellation as a stream stall — the #477 confusion in reverse",
            )
        }

    /**
     * **The same control for #476's arm (#495, item 3): a parent deadline cancelling the connection is
     * not the QPACK pump's own expiry.**
     *
     * `readCriticalQpackStream` names a `TimeoutCancellationException` out of a pump as
     * [Http3Violation.QpackPumpDeadlineExpired] and aborts the connection with it — a critical stream
     * dying must be loud (RFC 9204 §4.2). But a parent `withTimeout` cancels the router child WITH its
     * own `TimeoutCancellationException` (see [aParentDeadlineCancellingTheRouterIsNotAStreamDeadline]),
     * so keyed on the type alone that arm reported a teardown as the pump's deadline: `connectionError`
     * set, and `closeWithError(QPACK_ENCODER_STREAM_ERROR)` sent to a peer that did nothing wrong. Only
     * the job tells the two apart — the pump reads with no deadline, so a `TimeoutCancellationException`
     * arriving while this coroutine is still active can only be a read deadline; one arriving cancelled
     * is somebody else's.
     */
    @Test
    fun aParentDeadlineCancellingTheConnectionIsNotAQpackPumpDeadline() =
        recordedTest {
            // The peer's encoder stream: its type byte, then silence — the pump parks on an unbounded read.
            val peerEncoder = StalledStream(prefix = listOf(Http3StreamType.QPACK_ENCODER.toInt()))
            lateinit var connection: Http3Connection
            try {
                withTimeout(1.seconds) {
                    val scope =
                        FakeQuicConnection(
                            ClientStreams().outgoing(),
                            incoming = listOf(peerStream(7, peerEncoder)),
                        )
                    connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                    // withTimeout's scope waits on its children: the router, parked in the encoder pump.
                }
                fail("withTimeout(1s) around a router parked in a QPACK pump must expire, not return")
            } catch (e: TimeoutCancellationException) {
                // The parent's deadline — the one that is supposed to fire here.
            }

            assertNull(
                connection.connectionError,
                "the connection scope was cancelled by a parent withTimeout(1s) while the peer encoder pump " +
                    "was parked on a read with no deadline of its own. The pump received that parent's " +
                    "TimeoutCancellationException, and a connection error here means readCriticalQpackStream " +
                    "keyed on the exception's type alone and reported a teardown as the pump's own deadline " +
                    "(#495): the QPACK_ENCODER_STREAM_ERROR it sends blames a peer that did nothing wrong",
            )
        }

    // --- #513: one read-deadline policy for both roles --------------------------------------------

    /**
     * **An idle reserved/GREASE stream is drained without a deadline (#513, the client half).**
     *
     * `route()` drains a stream type it does not implement (RFC 9114 §6.2/§9: reserved and GREASE stream
     * types must be tolerated) purely to keep the peer's flow-control window for it open. The drain read
     * with no explicit deadline — which is *not* the same as no deadline: the no-arg
     * [com.ditchoom.http.h3.OwnedSource.read] consults the **stream's** [Deadline], and a QUIC stream
     * carries the transport's `Deadline.Within(15.seconds)`. A reserved stream that sends nothing is
     * exactly what §9 describes, so at 15s the read raised `TimeoutCancellationException`, `route()`'s
     * stalled-stream arm reported an idle-by-design stream as a stall, and nothing read it again.
     *
     * Same rule as the QPACK pumps (#472) and the server's drain (#513): a read that is waiting on
     * something the peer already owes gets [TransportConfig.readPolicy]; a stream that is idle by design
     * gets no deadline and leaves liveness to the connection's idle timeout.
     */
    @Test
    fun anIdleGreaseStreamIsDrainedWithoutADeadline() =
        recordedTest {
            // 0x21 — a reserved stream type of the form 0x1f * N + 0x21 (§6.2.3), one byte on the wire.
            val greaseStream =
                SilentThenSpeakingStream(
                    first = listOf(0x21),
                    // Longer than the 15s default, so a deadline armed on the drain expires inside the silence.
                    silence = 20.seconds,
                    afterSilence = listOf(0xDE, 0xAD),
                )
            val scope =
                FakeQuicConnection(
                    ClientStreams().outgoing(),
                    incoming = listOf(peerStream(11, greaseStream), peerControlStream(clientSettings())),
                )

            val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
            connection.peerSettings()
            testScheduler.advanceUntilIdle()

            assertTrue(
                greaseStream.readToEnd,
                "the peer opened a reserved (GREASE) unidirectional stream, said nothing on it for 20s — longer " +
                    "than the default 15s read deadline — and then wrote. The drain keeping its flow-control " +
                    "window open must still have been reading: false means the drain's read carried the stream's " +
                    "own 15s Deadline and expired in ordinary silence (#513). " +
                    "connectionError=${connection.connectionError}",
            )
            assertNull(connection.connectionError, "a quiet reserved stream is not a connection error")
        }

    /**
     * **A peer unidirectional stream that never sends its type is abandoned by name (#513, the client
     * half).** The server bounds this read (#511/#509) while `route()` read it with no bound at all, so a
     * peer that opened a unidirectional stream and said nothing was waited on forever — a router child
     * parked for the life of the connection with no name, nothing told to the peer, and no way for the
     * two roles to be reasoned about together.
     *
     * #513 settles that: the *head* of a peer-initiated stream — the read waiting for what the peer
     * already owes, here its type prefix (RFC 9114 §6.2) — is bounded by [TransportConfig.readPolicy] on
     * both roles, and giving up on it is named and reaches the peer, exactly as
     * [aStalledPeerBidiStreamIsAbandonedByName_andTheConnectionSurvives] requires of a bidirectional one.
     */
    @Test
    fun aPeerUniStreamThatNeverSendsItsTypeIsAbandonedByName() =
        recordedTest {
            val stalled = StalledStream(prefix = emptyList()) // opened, then silent: not even a type
            lateinit var connection: Http3Connection
            // Not the plain in-scope bootstrap: with the type read unbounded the router parks forever and
            // coroutineScope would wait on it. A separate job lets the clock be run out past the deadline.
            val connectionJob =
                launch {
                    coroutineScope {
                        val scope =
                            FakeQuicConnection(
                                ClientStreams().outgoing(),
                                incoming = listOf(peerStream(11, stalled), peerControlStream(clientSettings())),
                            )
                        connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                    }
                }
            try {
                testScheduler.advanceTimeBy(20.seconds) // past the 15s default read deadline
                testScheduler.runCurrent()

                assertEquals(
                    Disposition.Reset(Http3ErrorCode.REQUEST_CANCELLED),
                    stalled.disposition,
                    "peer uni stream 11 sent nothing — not even its type — for 20s, past the default 15s read " +
                        "deadline. It must be abandoned by name with H3_REQUEST_CANCELLED (RFC 9114 §4.1.1), the " +
                        "way the server has abandoned the same stall since #511; Open means this router is still " +
                        "waiting on it and will wait for the life of the connection (#513). " +
                        "connectionError=${connection.connectionError}",
                )
                assertNull(connection.connectionError, "one stalled peer stream must not become a connection error")
            } finally {
                connectionJob.cancelAndJoin()
            }
        }

    // --- #530: a peer that closes a critical stream ends the connection ---------------------------

    /**
     * A peer critical stream that delivers [prefix] and then **FINs** — the RFC 9114 §6.2.1 /
     * RFC 9204 §4.2 violation itself: "The sender MUST NOT close the control stream […] If either
     * control stream is closed at any point, this MUST be treated as a connection error of type
     * H3_CLOSED_CRITICAL_STREAM", and, for the QPACK instruction streams, "Closure of either
     * unidirectional stream type MUST be treated as a connection error of type
     * H3_CLOSED_CRITICAL_STREAM".
     */
    private fun peerStreamThatFins(
        id: Long,
        prefix: List<Int>,
    ): QuicIncomingStream = peerStream(id, RecordingByteStream(listOf(dataChunk(prefix), Outcome.failed(End.PeerFinished))))

    /**
     * Peer streams delivered on a connection that stays **live** for [liveFor] afterwards.
     * [FakeQuicConnection.handleStreams] returns when its streams run out, so a plain list is a connection that ends
     * as soon as its streams are handed out; this keeps it open while the streams are read.
     */
    private fun liveStreams(
        vararg streams: QuicIncomingStream,
        liveFor: Duration = 1.seconds,
    ): Flow<QuicIncomingStream> =
        flow {
            for (stream in streams) emit(stream)
            delay(liveFor)
        }

    /**
     * **A peer that FINs its control stream ends the connection with H3_CLOSED_CRITICAL_STREAM (#530).**
     *
     * RFC 9114 §6.2.1 is unconditional: "The sender MUST NOT close the control stream, and the receiver
     * MUST NOT request that the sender close the control stream. If either control stream is closed at
     * any point, this MUST be treated as a connection error of type H3_CLOSED_CRITICAL_STREAM." *Either*
     * — so a client closing its own and a server closing its own are the same violation, and this is the
     * client observing the server's half of it.
     *
     * The control stream here does everything right (type prefix `0x00`, SETTINGS as its first frame) and
     * then FINs while the connection is live. `readControlFrames` simply `break`ed on that end-of-stream:
     * the handler returned, the router child completed, nothing was recorded, and the connection carried
     * on with no way to learn a GOAWAY, a MAX_PUSH_ID, or a CANCEL_PUSH ever again — the machinery §6.2.1
     * calls critical, gone, with the connection reporting itself healthy.
     */
    @Test
    fun aPeerThatClosesItsControlStreamEndsTheConnection() =
        recordedTest {
            lateinit var connection: Http3Connection
            lateinit var scope: FakeQuicConnection
            coroutineScope {
                scope =
                    FakeQuicConnection(
                        ClientStreams().outgoing(),
                        liveStreams(peerControlStream(clientSettings(), endsWith = StreamEnding.PeerFin)),
                    )
                connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
            }

            val error =
                assertNotNull(
                    connection.connectionError,
                    "the peer sent valid SETTINGS on its control stream and then FINed it while the connection was " +
                        "live. RFC 9114 §6.2.1 makes that a connection error of type H3_CLOSED_CRITICAL_STREAM; null " +
                        "means the control handler returned on end-of-stream and the connection kept going without " +
                        "the stream it depends on (#530)",
                )
            assertEquals(
                Http3Violation.ClosedCriticalStream(CriticalStreamType.CONTROL),
                error.violation,
                "the reason must name the stream that was closed, typed — not a generic control-stream failure",
            )
            assertEquals(
                Http3ErrorCode.CLOSED_CRITICAL_STREAM,
                withTimeout(5.seconds) { scope.closeErrorCode.await() },
                "the CONNECTION_CLOSE must carry H3_CLOSED_CRITICAL_STREAM (RFC 9114 §8.1)",
            )
        }

    /**
     * **The same for the peer's QPACK encoder stream (#530).** RFC 9204 §4.2: "The sender MUST NOT close
     * either of these streams, and the receiver MUST NOT request that the sender close either of these
     * streams. Closure of either unidirectional stream type MUST be treated as a connection error of type
     * H3_CLOSED_CRITICAL_STREAM."
     *
     * The stream carries a valid Set Dynamic Table Capacity and then FINs. The pump's `reader.next() ?:
     * break` treated that exactly as it treats a healthy exit, so the decoder's dynamic table stopped
     * tracking the peer's encoder table with nothing recorded — and the next response whose field section
     * references the table blocks on a Required Insert Count that can never be raised (#472's symptom
     * reached from a different cause).
     */
    @Test
    fun aPeerThatClosesItsQpackEncoderStreamEndsTheConnection() =
        recordedTest {
            lateinit var connection: Http3Connection
            lateinit var scope: FakeQuicConnection
            coroutineScope {
                scope =
                    FakeQuicConnection(
                        ClientStreams().outgoing(),
                        liveStreams(
                            peerStreamThatFins(
                                id = 7,
                                prefix =
                                    listOf(Http3StreamType.QPACK_ENCODER.toInt()) +
                                        encoderBytes(QpackEncoderInstruction.SetCapacity(0)),
                            ),
                        ),
                    )
                connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
            }

            val error =
                assertNotNull(
                    connection.connectionError,
                    "the peer opened its QPACK encoder stream, sent a valid instruction, and FINed it while the " +
                        "connection was live. RFC 9204 §4.2 makes that a connection error of type " +
                        "H3_CLOSED_CRITICAL_STREAM; null means the pump returned on end-of-stream and this " +
                        "decoder's table silently stopped tracking the peer's (#530)",
                )
            assertEquals(
                Http3Violation.ClosedCriticalStream(CriticalStreamType.QPACK_ENCODER),
                error.violation,
                "the reason must name the QPACK encoder stream",
            )
            assertEquals(Http3ErrorCode.CLOSED_CRITICAL_STREAM, withTimeout(5.seconds) { scope.closeErrorCode.await() })
        }

    /**
     * **The same for the peer's QPACK decoder stream (#530).** §4.2 names *both* instruction streams, and
     * this one is what acknowledges our encoder's insertions — closing it strands every dynamic entry we
     * ever insert as un-acknowledged, so the encoder can never evict and eventually refuses to insert.
     */
    @Test
    fun aPeerThatClosesItsQpackDecoderStreamEndsTheConnection() =
        recordedTest {
            lateinit var connection: Http3Connection
            coroutineScope {
                val scope =
                    FakeQuicConnection(
                        ClientStreams().outgoing(),
                        liveStreams(
                            peerStreamThatFins(
                                id = 11,
                                prefix =
                                    listOf(Http3StreamType.QPACK_DECODER.toInt()) +
                                        decoderBytes(QpackDecoderInstruction.StreamCancellation(Http3StreamId(0))),
                            ),
                        ),
                    )
                connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
            }

            assertEquals(
                Http3Violation.ClosedCriticalStream(CriticalStreamType.QPACK_DECODER),
                connection.connectionError?.violation,
                "the peer FINed its QPACK decoder stream while the connection was live — RFC 9204 §4.2 makes that " +
                    "a connection error of type H3_CLOSED_CRITICAL_STREAM (#530)",
            )
        }

    /**
     * **The connection ending under the critical-stream readers is not a closed critical stream.**
     *
     * A read on a stream the peer never finished throws the connection's close when the connection goes
     * away — ours or theirs — and only the peer's FIN reads as end-of-stream. Here both reads end with
     * that close *before* the peer-stream flow completes, the ordering a local close produces when the
     * readers wake ahead of the router. The connection must record nothing and send no HTTP/3 code.
     */
    @Test
    fun theConnectionEndingUnderTheCriticalStreamsIsNotAViolation() =
        recordedTest {
            lateinit var connection: Http3Connection
            lateinit var scope: FakeQuicConnection
            val closedLocally = StreamEnding.ConnectionGone(QuicConnectionEnd.ByASide.ByLocal(QuicError.NoError))
            coroutineScope {
                scope =
                    FakeQuicConnection(
                        ClientStreams().outgoing(),
                        liveStreams(
                            peerStream(
                                3,
                                OpenCriticalStream(
                                    listOf(Http3StreamType.CONTROL.toInt()) + frameBytes(clientSettings()),
                                    openFor = 100.milliseconds,
                                    endsWith = closedLocally,
                                ),
                            ),
                            peerStream(
                                7,
                                OpenCriticalStream(
                                    listOf(Http3StreamType.QPACK_ENCODER.toInt()) +
                                        encoderBytes(QpackEncoderInstruction.SetCapacity(0)),
                                    openFor = 100.milliseconds,
                                    endsWith = closedLocally,
                                ),
                            ),
                            // The flow completes well after both reads have ended.
                            liveFor = 1.seconds,
                        ),
                    )
                connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
            }

            assertNull(
                connection.connectionError,
                "both critical-stream reads ended with the connection's close while the peer-stream flow was still " +
                    "running. That is the connection going away, not the peer closing a critical stream — reporting " +
                    "H3_CLOSED_CRITICAL_STREAM here blames the peer for our own close",
            )
            assertFalse(
                scope.closeErrorCode.isCompleted,
                "and no CONNECTION_CLOSE carrying an HTTP/3 error code may be sent for the connection's own end",
            )
        }

    /**
     * **The peer's FIN on its control stream is a violation whenever it is read.**
     *
     * End-of-stream is the peer's FIN and nothing else, so what it means cannot depend on whether the
     * peer-stream flow happened to complete before the reader got to it. Here the flow completes at once
     * and the FIN is read a second later: the order is explicit, not left to the dispatcher. RFC 9114
     * §6.2.1 — "If either control stream is closed at any point, this MUST be treated as a connection
     * error of type H3_CLOSED_CRITICAL_STREAM."
     */
    @Test
    fun aControlStreamFinReadAfterThePeerStreamFlowCompletedIsStillAViolation() =
        recordedTest {
            lateinit var connection: Http3Connection
            lateinit var scope: FakeQuicConnection
            coroutineScope {
                scope =
                    FakeQuicConnection(
                        ClientStreams().outgoing(),
                        incoming =
                            listOf(
                                peerStream(
                                    3,
                                    OpenCriticalStream(
                                        listOf(Http3StreamType.CONTROL.toInt()) + frameBytes(clientSettings()),
                                        openFor = 1.seconds,
                                        endsWith = StreamEnding.PeerFin,
                                    ),
                                ),
                            ),
                    )
                connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
            }

            assertEquals(
                Http3Violation.ClosedCriticalStream(CriticalStreamType.CONTROL),
                connection.connectionError?.violation,
                "the peer FINed its control stream; the read returned end-of-stream, which is the peer's FIN and " +
                    "nothing else. Whether the peer-stream flow completed before the reader got there must not " +
                    "decide whether that is reported — null means a timing flag, not the read, chose the verdict",
            )
        }

    /** Encodes one QPACK decoder instruction to the bytes a peer would put on the wire. */
    private fun decoderBytes(instruction: QpackDecoderInstruction): List<Int> {
        val buf = FixtureBuffers.allocate(256.bytes)
        QpackDecoderInstructionCodec.encode(buf, instruction)
        buf.resetForRead()
        return (0 until buf.remaining()).map { buf.readByte().toInt() and 0xFF }
    }

    // --- tests --------------------------------------------------------------

    @Test
    fun bootstrap_opensThreeUniStreams_andWritesControlPrefixAndSettings() =
        recordedTest {
            coroutineScope {
                val client = ClientStreams()
                val scope = FakeQuicConnection(client.outgoing(), incoming = emptyList())

                bootstrapClient(this, scope, TransportConfig.Default.leaked())

                assertEquals(0, scope.remainingUniStreams, "bootstrap should open exactly three uni streams")
                // The client advertises a usable QPACK dynamic table (capacity 4096, 100 blocked streams) and the
                // largest field section it will take (RFC 9114 §4.2.2).
                val advertised =
                    Http3Frame.Settings(
                        listOf(
                            Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 4096L),
                            Http3Setting(Http3SettingId.QPACK_BLOCKED_STREAMS, 100L),
                            Http3Setting(Http3SettingId.MAX_FIELD_SECTION_SIZE, 64L * 1024),
                        ),
                    )
                assertEquals(
                    listOf(Http3StreamType.CONTROL.toInt()) + frameBytes(advertised),
                    client.control.written,
                    "control stream = type prefix 0x00 then the client SETTINGS frame",
                )
                assertEquals(listOf(Http3StreamType.QPACK_ENCODER.toInt()), client.qpackEncoder.written)
                assertEquals(listOf(Http3StreamType.QPACK_DECODER.toInt()), client.qpackDecoder.written)
            }
        }

    @Test
    fun peerSettings_resolvesFromPeerControlStream() =
        recordedTest {
            coroutineScope {
                val peerSettings =
                    Http3Frame.Settings(
                        listOf(
                            Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L),
                            Http3Setting(Http3SettingId.MAX_FIELD_SECTION_SIZE, 16384L),
                            Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L),
                        ),
                    )
                val scope = FakeQuicConnection(ClientStreams().outgoing(), listOf(peerControlStream(peerSettings)))

                val settings = bootstrapClient(this, scope, TransportConfig.Default.leaked()).peerSettings()

                assertEquals(ByteCount.ZERO, settings.qpackMaxTableCapacity)
                assertEquals(16384L, settings.maxFieldSectionSize)
                assertTrue(settings.enableConnectProtocol, "ENABLE_CONNECT_PROTOCOL=1 should parse as true")
            }
        }

    @Test
    fun peerSettings_resolvesWithQpackAndPushStreamsPresent() =
        recordedTest {
            coroutineScope {
                // Peer QPACK encoder (id 7) carrying one benign instruction (Set Dynamic Table Capacity 0
                // = 0x20), then drained, and a push stream (id 11) with push ENABLED (maxPushId = 8). The
                // push id (1) is within the limit, so the push stream is accepted and processed
                // concurrently; ended before its response, it fails that one push. Neither stream blocks the peer
                // control stream from resolving SETTINGS. (A *malformed* encoder instruction would instead
                // be a connection error of type QPACK_ENCODER_STREAM_ERROR — covered in the corpus.)
                val peerQpackEncReads =
                    RecordingByteStream(
                        listOf(dataChunk(listOf(Http3StreamType.QPACK_ENCODER.toInt(), 0x20))),
                        StreamEnding.ConnectionGone(),
                    )
                val peerQpackEnc = peerStream(7, peerQpackEncReads)
                val peerPush =
                    peerStream(
                        11,
                        RecordingByteStream(
                            listOf(dataChunk(listOf(Http3StreamType.PUSH.toInt(), 0x01)), Outcome.failed(End.PeerFinished)),
                        ),
                    )
                val scope =
                    FakeQuicConnection(
                        ClientStreams().outgoing(),
                        incoming = listOf(peerQpackEnc, peerPush, peerControlStream(clientSettings())),
                    )

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked(), maxPushId = 8)
                val settings = connection.peerSettings()

                assertEquals(0L, settings.qpackBlockedStreams)
                assertEquals(Http3ErrorCode.NO_ERROR, peerQpackEncReads.stopCode, "peer QPACK stream should be drained then closed")
                assertNull(connection.connectionError, "a within-limit push stream must not abort the connection")
            }
        }

    /**
     * A pushed response the application never reads does not outlive the connection. Its push stream's handler parks
     * until the response is closed; nothing cancels a stream handler on 5.0, so a handler that waited for the close
     * alone would keep the router, and the connection's block, from ever ending.
     */
    @Test
    fun anUnreadPushedResponseDoesNotOutliveTheConnection() =
        recordedTest {
            val pushed =
                RecordingByteStream(
                    listOf(dataChunk(listOf(Http3StreamType.PUSH.toInt(), 0x00) + okResponseBytes())),
                    StreamEnding.ConnectionGone(),
                )
            withTimeout(10.seconds) {
                coroutineScope {
                    val scope =
                        FakeQuicConnection(
                            ClientStreams().outgoing(),
                            incoming = listOf(peerStream(11, pushed), peerControlStream(clientSettings())),
                        )
                    bootstrapClient(this, scope, TransportConfig.Default.leaked(), maxPushId = 8).peerSettings()
                    // The scope returns once the router has: the connection's streams ran out, so it has ended.
                }
            }
        }

    /**
     * A pushed response the application never took gives its buffers back once the connection ends: its stream
     * processor and the bytes it held return to the connection's pool.
     */
    @Test
    fun anUntakenPushedResponseReleasesItsBuffersWhenTheConnectionEnds() =
        recordedTest {
            val pushed =
                RecordingByteStream(
                    listOf(
                        dataChunk(listOf(Http3StreamType.PUSH.toInt(), 0x00) + okResponseBytes()),
                        dataChunk(frameBytes(Http3Frame.Data(asciiBuffer("css")))),
                    ),
                    StreamEnding.ConnectionGone(),
                )
            val buffers = TrackingBuffers(BufferFactory.managed())
            val connection =
                FakeQuicConnection(
                    ClientStreams().outgoing(),
                    incoming = listOf(peerStream(11, pushed), peerControlStream(clientSettings())),
                    bufferFactory = buffers,
                )
            val config = TransportConfig.Default.leaked()
            val link = QuicLink(connection, config)
            coroutineScope { Http3Connection.bootstrap(this, link, config, maxPushId = 8).peerSettings() }
            assertEquals(0, buffers.outstandingIn(link.pool), "buffers still out once the connection ended with an untaken push")
        }

    /**
     * A push whose stream the server finished before the connection ended stays readable: the bytes the connection
     * still holds are the pushed response's, and its close is the application's. The push stream's handler, woken by
     * the connection's end, must not stop the stream under the response.
     */
    @Test
    fun aCompletePushStaysReadableAfterTheConnectionEnds() =
        recordedTest {
            val pushId = 2L
            val pushed =
                RecordingByteStream(
                    listOf(
                        dataChunk(listOf(Http3StreamType.PUSH.toInt(), pushId.toInt()) + okResponseBytes()),
                        dataChunk(frameBytes(Http3Frame.Data(asciiBuffer("css")))),
                        Outcome.failed(End.PeerFinished),
                    ),
                )
            val promise =
                Http3Frame.PushPromise(
                    pushId,
                    encodedFieldSection(
                        listOf(
                            QpackHeaderField(":method", "GET"),
                            QpackHeaderField(":scheme", "https"),
                            QpackHeaderField(":authority", "h.test"),
                            QpackHeaderField(":path", "/pushed.css"),
                        ),
                    ),
                )
            val request = RecordingByteStream(listOf(dataChunk(frameBytes(promise) + okResponseBytes()), Outcome.failed(End.PeerFinished)))
            val body =
                coroutineScope {
                    val scope =
                        FakeQuicConnection(
                            ClientStreams().outgoing(),
                            incoming = listOf(peerStream(11, pushed), peerControlStream(clientSettings())),
                            bidi = ArrayDeque(listOf(FakeStream(0, request))),
                        )
                    val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked(), maxPushId = 8)
                    connection
                        .request(
                            Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/")),
                        ).close()
                    val response = connection.pushes.first().response()
                    // The connection's streams have run out: it has ended, and the push handler has woken.
                    testScheduler.advanceUntilIdle()
                    try {
                        val text =
                            response.body
                                .retainAll(64.MiB)
                                .orReturn { throw AssertionError("body: $it") }
                                .use { it.contiguous() }
                        text.readText(text.remaining())
                    } finally {
                        response.close()
                    }
                }
            assertEquals("css", body)
        }

    @Test
    fun pushStreamWhenPushDisabled_abortsConnectionWithIdError() =
        recordedTest {
            coroutineScope {
                // A server push when the client never sent MAX_PUSH_ID (push disabled, the default) is a
                // connection error of type H3_ID_ERROR (RFC 9114 §4.6).
                val peerPush =
                    peerStream(
                        11,
                        RecordingByteStream(
                            listOf(dataChunk(listOf(Http3StreamType.PUSH.toInt(), 0x00)), Outcome.failed(End.PeerFinished)),
                        ),
                    )
                val scope =
                    FakeQuicConnection(
                        ClientStreams().outgoing(),
                        incoming = listOf(peerControlStream(clientSettings()), peerPush),
                    )

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked()) // push disabled
                val error = connection.awaitConnectionError()
                assertEquals(Http3ErrorCode.ID_ERROR, error.errorCode, "push when disabled ⇒ H3_ID_ERROR")
            }
        }

    @Test
    fun pushPromiseWhenTheClientNeverSentMaxPushId_abortsConnectionWithIdError() =
        recordedTest {
            coroutineScope {
                // RFC 9114 §7.2.5: a PUSH_PROMISE whose push id exceeds the maximum the client granted is a connection error of
                // type H3_ID_ERROR; this client never sends MAX_PUSH_ID (§7.2.7), so it has granted none and any push id exceeds it.
                val promise =
                    Http3Frame.PushPromise(
                        0,
                        encodedFieldSection(
                            listOf(
                                QpackHeaderField(":method", "GET"),
                                QpackHeaderField(":scheme", "https"),
                                QpackHeaderField(":authority", "h.test"),
                                QpackHeaderField(":path", "/pushed"),
                            ),
                        ),
                    )
                val response = RecordingByteStream(listOf(dataChunk(frameBytes(promise) + okResponseBytes()), Outcome.failed(End.PeerFinished)))
                val scope =
                    FakeQuicConnection(
                        ClientStreams().outgoing(),
                        incoming = listOf(peerControlStream(clientSettings())),
                        bidi = ArrayDeque(listOf(FakeStream(0, response))),
                    )

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                runCatching {
                    connection.request(Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/"))).close()
                }
                val error = withTimeout(5.seconds) { connection.awaitConnectionError() }
                assertEquals(Http3ErrorCode.ID_ERROR, error.errorCode, "PUSH_PROMISE without MAX_PUSH_ID ⇒ H3_ID_ERROR (§7.2.5)")
            }
        }

    @Test
    fun peerSettings_firstControlFrameNotSettings_throws() =
        recordedTest {
            coroutineScope {
                // Control stream whose first frame is DATA — a protocol violation.
                val data =
                    Http3Frame.Data(
                        FixtureBuffers.allocate(1.bytes).also {
                            it.writeByte(0x41)
                            it.resetForRead()
                        },
                    )
                val controlBytes = listOf(Http3StreamType.CONTROL.toInt()) + frameBytes(data)
                val peerControl =
                    peerStream(3, RecordingByteStream(listOf(dataChunk(controlBytes), Outcome.failed(End.PeerFinished))))
                val scope = FakeQuicConnection(ClientStreams().outgoing(), incoming = listOf(peerControl))

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                val e = assertFailsWith<Http3StreamException> { connection.peerSettings() }
                assertEquals(Http3ErrorCode.MISSING_SETTINGS, e.errorCode, "first non-SETTINGS control frame ⇒ H3_MISSING_SETTINGS")
            }
        }

    @Test
    fun peerSettings_connectionClosesBeforeSettings_throws() =
        recordedTest {
            coroutineScope {
                // No incoming streams → the streams flow completes before any SETTINGS arrive.
                val scope = FakeQuicConnection(ClientStreams().outgoing(), incoming = emptyList())
                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                assertFailsWith<Http3StreamException> { connection.peerSettings() }
            }
        }

    @Test
    fun router_ignoresPeerBidirectionalStream() =
        recordedTest {
            coroutineScope {
                // id 1 = server-initiated bidirectional — closed, not parsed.
                val peerBidi = RecordingByteStream(listOf(dataChunk(listOf(0x00, 0x00)), Outcome.failed(End.PeerFinished)))
                val scope =
                    FakeQuicConnection(
                        ClientStreams().outgoing(),
                        incoming = listOf(peerStream(1, peerBidi), peerControlStream(clientSettings())),
                    )

                bootstrapClient(this, scope, TransportConfig.Default.leaked()).peerSettings() // resolves despite the bidi stream

                assertEquals(Http3ErrorCode.NO_ERROR, peerBidi.stopCode, "a peer bidirectional stream should be closed, not parsed")
            }
        }

    /** Encode one QPACK encoder-stream instruction (RFC 9204 §4.3) to its wire bytes. */
    private fun encoderInstructionBytes(instruction: QpackEncoderInstruction): List<Int> {
        val buf = FixtureBuffers.allocate(64.bytes)
        QpackEncoderInstructionCodec.encode(buf, instruction)
        buf.resetForRead()
        return (0 until buf.remaining()).map { buf.readByte().toInt() and 0xFF }
    }

    /**
     * A decoder uni stream whose first write (bootstrap's QPACK_DECODER type prefix) succeeds, but every
     * later write meets the connection's end — modelling the connection tearing down underneath an
     * in-flight decoder-stream write.
     */
    private class ClosedAfterFirstWriteByteStream :
        OwnedStream,
        PeerSees {
        var writeAttempts = 0
            private set
        private var closed = false

        override val isOpen: Boolean get() = !closed
        override val readPolicy: Deadline = Deadline.Within(15.seconds)
        override val writePolicy: Deadline = Deadline.Within(15.seconds)

        override suspend fun read(deadline: Duration): Outcome<ReadBuffer> = Outcome.failed(End.PeerFinished)

        override suspend fun writeAvailable(
            buffer: ReadBuffer,
            deadline: Duration,
        ): WriteResult = throw UnsupportedOperationException("written through the 5.0 fake")

        override fun written(
            bytes: ReadBuffer,
            fin: Boolean,
        ) {
            writeAttempts++
            if (writeAttempts > 1) throw PeerConnectionGone()
            while (bytes.remaining() > 0) bytes.readByte()
        }

        override suspend fun close() {
            closed = true
        }

        override fun reset(code: Long) {
            closed = true
        }
    }

    /**
     * **The connection closing under the encoder's capacity instruction ends encoder setup, not the
     * connection's scope.** Once the peer's SETTINGS allow a dynamic table, the client writes a Set
     * Dynamic Table Capacity on its QPACK encoder stream. A connection closed right after SETTINGS
     * arrived makes that write meet the connection's end; escaping the launched setup
     * coroutine fails the connection's scope, so a caller that simply closed its connection gets the
     * close thrown back at it.
     */
    @Test
    fun encoderCapacityWrite_racingConnectionClose_endsSetupQuietly() =
        recordedTest {
            val throwingEncoder = ClosedAfterFirstWriteByteStream()
            val outgoing =
                ArrayDeque<QuicSendStream>(
                    listOf(
                        FakeSend(2, RecordingByteStream()),
                        FakeSend(6, throwingEncoder),
                        FakeSend(10, RecordingByteStream()),
                    ),
                )
            val dynamicSettings =
                Http3Frame.Settings(
                    listOf(
                        Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 4096L),
                        Http3Setting(Http3SettingId.QPACK_BLOCKED_STREAMS, 16L),
                    ),
                )

            val outcome =
                runCatching {
                    coroutineScope {
                        val scope = FakeQuicConnection(outgoing, incoming = listOf(peerControlStream(dynamicSettings)))
                        val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                        withTimeout(5.seconds) { connection.peerSettings() }
                    }
                }

            assertTrue(throwingEncoder.writeAttempts >= 2, "sanity: the Set Dynamic Table Capacity write must have been attempted")
            assertNull(
                outcome.exceptionOrNull(),
                "the connection closed while the encoder's capacity instruction was being written; that ends " +
                    "encoder setup, it must not escape into the connection's scope and fail it",
            )
        }

    @Test
    fun decoderInstructionWrite_racingConnectionClose_isSwallowed_notPropagated() =
        recordedTest {
            // RFC 9204 §4.4.3: a peer encoder insert drives our decoder to emit an Insert Count Increment
            // on our decoder stream. Here that decoder-stream write lands as the connection tears down, so
            // the write meets the connection's end. The ack/ICI is moot once the connection is gone, so
            // writeDecoderInstruction must swallow it — it must NOT escape route() and cancel the router
            // (the productionServerRole_dynamicQpackRoundTrip CI flake). The peer encoder stream first sets
            // a non-zero table capacity, then inserts an entry that triggers the increment.
            val encoderBytes =
                encoderInstructionBytes(QpackEncoderInstruction.SetCapacity(4096)) +
                    encoderInstructionBytes(QpackEncoderInstruction.InsertWithLiteralName("x-token", "v"))
            val peerEncoder =
                peerStream(
                    7, // server-initiated unidirectional
                    RecordingByteStream(
                        listOf(dataChunk(listOf(Http3StreamType.QPACK_ENCODER.toInt()) + encoderBytes)),
                        StreamEnding.ConnectionGone(),
                    ),
                )
            val throwingDecoder = ClosedAfterFirstWriteByteStream()
            val outgoing =
                ArrayDeque<QuicSendStream>(
                    listOf(
                        FakeSend(2, RecordingByteStream()),
                        FakeSend(6, RecordingByteStream()),
                        FakeSend(10, throwingDecoder),
                    ),
                )

            // The whole connection lifecycle runs inside this scope; it joins the router (incoming is finite)
            // before returning, so the connection's end escaping route() would surface here as a test failure.
            val connection =
                coroutineScope {
                    val scope =
                        FakeQuicConnection(
                            outgoing,
                            incoming = listOf(peerEncoder, peerControlStream(clientSettings())),
                        )
                    val conn = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                    withTimeout(5.seconds) { conn.peerSettings() }
                    conn
                }

            assertTrue(throwingDecoder.writeAttempts >= 2, "the Insert Count Increment write must have been attempted")
            assertNull(connection.connectionError, "a moot decoder ack racing close must not become a connection error")
        }

    // --- critical stream creation (RFC 9114 §6.2 / RFC 9204 §4.2) -----------

    /** A peer uni stream carrying only its [type] prefix, left open until the connection goes away. */
    private fun peerUniStream(
        id: Long,
        type: Long,
    ): QuicIncomingStream = peerStream(id, RecordingByteStream(listOf(dataChunk(listOf(type.toInt()))), StreamEnding.ConnectionGone()))

    /** Runs a connection whose peer opens [incoming], joins the router, and returns the connection. */
    private suspend fun connectionAfterRouting(incoming: List<QuicIncomingStream>): Http3Connection =
        coroutineScope {
            val scope = FakeQuicConnection(ClientStreams().outgoing(), incoming = incoming)
            bootstrapClient(this, scope, TransportConfig.Default.leaked())
        }

    @Test
    fun secondPeerQpackEncoderStream_isAStreamCreationConnectionError() =
        recordedTest {
            // RFC 9204 §4.2: one QPACK encoder stream per peer; a second instance MUST be a connection
            // error of type H3_STREAM_CREATION_ERROR. Not bookkeeping — each critical stream is read by
            // its own router coroutine, so a second encoder stream puts two of them into
            // QpackDecoderDriver.applyEncoderInstruction, which is written for a single feeder: the insert
            // count one captured under the table lock can be overtaken before it reports under the
            // acknowledgment lock.
            val connection =
                connectionAfterRouting(
                    listOf(
                        peerUniStream(id = 7, type = Http3StreamType.QPACK_ENCODER),
                        peerUniStream(id = 11, type = Http3StreamType.QPACK_ENCODER),
                    ),
                )

            val error = connection.connectionError
            assertEquals(Http3Violation.DuplicateCriticalStream(CriticalStreamType.QPACK_ENCODER), error?.violation)
            assertEquals(Http3ErrorCode.STREAM_CREATION_ERROR, error?.errorCode)
        }

    @Test
    fun secondPeerControlStream_isAStreamCreationConnectionError() =
        recordedTest {
            // RFC 9114 §6.2, same rule for the control stream. The first one carries valid SETTINGS, so
            // the abort can only be the duplicate — not a malformed-control-stream error wearing its name.
            val connection =
                connectionAfterRouting(
                    listOf(
                        peerControlStream(clientSettings()),
                        peerUniStream(id = 11, type = Http3StreamType.CONTROL),
                    ),
                )

            val error = connection.connectionError
            assertEquals(Http3Violation.DuplicateCriticalStream(CriticalStreamType.CONTROL), error?.violation)
            assertEquals(Http3ErrorCode.STREAM_CREATION_ERROR, error?.errorCode)
        }

    @Test
    fun repeatedReservedUniStreams_areNotACriticalStreamDuplicate() =
        recordedTest {
            // The other half of the rule: only the three critical types are once-per-peer. Reserved/GREASE
            // streams (§6.2.3) may repeat and are drained, so keying the duplicate check on a raw stream
            // type — rather than the closed set of critical ones — would close the connection on a
            // perfectly conformant peer.
            val connection =
                connectionAfterRouting(
                    listOf(
                        peerControlStream(clientSettings()),
                        peerUniStream(id = 11, type = 0x21),
                        peerUniStream(id = 15, type = 0x21),
                    ),
                )

            assertNull(connection.connectionError, "reserved uni streams may repeat")
        }

    // --- request/response (RFC 9114 §4) -------------------------------------

    private fun encodedFieldSection(fields: List<QpackHeaderField>): ReadBuffer {
        val size = QpackFieldSectionCodec.wireSize(fields, EncodeContext.Empty).min
        val buf = FixtureBuffers.allocate(size.coerceAtLeast(1.bytes))
        QpackFieldSectionCodec.encode(buf, fields, EncodeContext.Empty)
        buf.resetForRead()
        return buf
    }

    private fun asciiBuffer(text: String): ReadBuffer {
        val buf = FixtureBuffers.allocate((text.length.coerceAtLeast(1)).bytes)
        buf.writeText(text)
        buf.resetForRead()
        return buf
    }

    private fun bufferOf(bytes: List<Int>): ReadBuffer {
        val buf = FixtureBuffers.allocate((bytes.size.coerceAtLeast(1)).bytes)
        for (b in bytes) buf.writeByte(b.toByte())
        buf.resetForRead()
        return buf
    }

    private fun fakeScopeWithBidi(
        delegate: CoroutineScope,
        bidi: QuicStream,
    ): FakeQuicConnection = FakeQuicConnection(ClientStreams().outgoing(), incoming = emptyList(), bidi = ArrayDeque(listOf(bidi)))

    @Test
    fun request_writesRequestHeaders_andDecodesResponse() =
        recordedTest {
            coroutineScope {
                val responseHeaders =
                    listOf(
                        QpackHeaderField(":status", "200"),
                        QpackHeaderField("content-type", "text/plain"),
                    )
                val responseBytes =
                    frameBytes(Http3Frame.Headers(encodedFieldSection(responseHeaders))) +
                        frameBytes(Http3Frame.Data(asciiBuffer("hello")))
                val recording = RecordingByteStream(listOf(dataChunk(responseBytes), Outcome.failed(End.PeerFinished)))
                val scope = fakeScopeWithBidi(this, FakeStream(0, recording))

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                val response =
                    connection.request(
                        Http3Request(method = Method.Get, authority = Authority("example.com"), path = RequestTarget("/")),
                    )

                assertEquals(200, response.status.code)
                assertEquals(listOf("content-type" to "text/plain"), response.headers.pairs())
                val body =
                    response.body
                        .retainAll(64.MiB)
                        .orReturn { throw AssertionError("body: $it") }
                        .use { it.contiguous() }
                assertEquals("hello", body.readText(body.remaining()))
                response.close()

                // The request stream carried exactly a HEADERS frame whose field section is the
                // pseudo-headers in RFC 9114 §4.3.1 order.
                val requestFrame = HandwrittenHttp3FrameCodec.decode(bufferOf(recording.written), DecodeContext.Empty)
                assertTrue(requestFrame is Http3Frame.Headers)
                assertEquals(
                    listOf(
                        QpackHeaderField(":method", "GET"),
                        QpackHeaderField(":scheme", "https"),
                        QpackHeaderField(":authority", "example.com"),
                        QpackHeaderField(":path", "/"),
                    ),
                    QpackFieldSectionCodec.decode((requestFrame as Http3Frame.Headers).encodedFieldSection, DecodeContext.Empty),
                )
            }
        }

    @Test
    fun request_withBody_sendsHeadersThenDataFrame() =
        recordedTest {
            coroutineScope {
                val recording =
                    RecordingByteStream(
                        listOf(
                            dataChunk(frameBytes(Http3Frame.Headers(encodedFieldSection(listOf(QpackHeaderField(":status", "204")))))),
                            Outcome.failed(End.PeerFinished),
                        ),
                    )
                val scope = fakeScopeWithBidi(this, FakeStream(0, recording))

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                val response =
                    connection.request(
                        Http3Request(
                            method = Method.Post,
                            authority = Authority("h.test"),
                            path = RequestTarget("/upload"),
                            body = RequestBody.Bytes(asciiBuffer("body!")),
                        ),
                    )

                assertEquals(204, response.status.code)
                assertEquals(emptyList<Pair<String, String>>(), response.headers.pairs())
                response.close()

                // Request stream = HEADERS frame, then a DATA frame carrying the body.
                val written = bufferOf(recording.written)
                assertTrue(HandwrittenHttp3FrameCodec.decode(written, DecodeContext.Empty) is Http3Frame.Headers)
                val dataFrame = HandwrittenHttp3FrameCodec.decode(written, DecodeContext.Empty)
                assertTrue(dataFrame is Http3Frame.Data)
                assertEquals("body!", (dataFrame as Http3Frame.Data).payload.let { it.readText(it.remaining()) })
            }
        }

    @Test
    fun request_responseMissingStatus_throws() =
        recordedTest {
            coroutineScope {
                val recording =
                    RecordingByteStream(
                        listOf(
                            dataChunk(
                                frameBytes(Http3Frame.Headers(encodedFieldSection(listOf(QpackHeaderField("content-type", "text/plain"))))),
                            ),
                            Outcome.failed(End.PeerFinished),
                        ),
                    )
                val scope = fakeScopeWithBidi(this, FakeStream(0, recording))
                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())

                // A missing :status is a malformed *message* (RFC 9114 §4.1.2): stream-scoped, so the
                // request stream is reset with H3_MESSAGE_ERROR — not a connection error.
                val e =
                    assertFailsWith<Http3StreamException> {
                        connection.request(
                            Http3Request(method = Method.Get, authority = Authority("example.com"), path = RequestTarget("/")),
                        )
                    }
                assertEquals(Http3ErrorCode.MESSAGE_ERROR, e.errorCode)
                // The request's FIN already ended our sending direction, so the reset reaches the peer as STOP_SENDING.
                assertEquals(Http3ErrorCode.MESSAGE_ERROR, recording.stopCode, "malformed message ⇒ stream reset, not connection close")
                assertEquals(null, connection.connectionError, "a stream-scoped error must not abort the connection")
            }
        }

    @Test
    fun request_surfacesTrailers() =
        recordedTest {
            coroutineScope {
                // Response: HEADERS(:status 200), DATA("hi"), then a trailing HEADERS section.
                val responseBytes =
                    frameBytes(Http3Frame.Headers(encodedFieldSection(listOf(QpackHeaderField(":status", "200"))))) +
                        frameBytes(Http3Frame.Data(asciiBuffer("hi"))) +
                        frameBytes(Http3Frame.Headers(encodedFieldSection(listOf(QpackHeaderField("x-trailer", "done")))))
                val recording = RecordingByteStream(listOf(dataChunk(responseBytes), Outcome.failed(End.PeerFinished)))
                val scope = fakeScopeWithBidi(this, FakeStream(0, recording))

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                val response =
                    connection.request(
                        Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/")),
                    )
                assertEquals(200, response.status.code)
                val body =
                    response.body
                        .retainAll(64.MiB)
                        .orReturn { throw AssertionError("body: $it") }
                        .use { it.contiguous() }
                assertEquals("hi", body.readText(body.remaining()))
                assertEquals(listOf("x-trailer" to "done"), assertIs<Trailers.Received>(response.trailers()).fields.pairs())
                response.close()
            }
        }

    // --- GOAWAY surfacing (RFC 9114 §7.2.6) ---------------------------------

    @Test
    fun goAway_isSurfacedFromControlStream() =
        recordedTest {
            coroutineScope {
                // Peer control stream: SETTINGS then GOAWAY(last-stream-id = 8).
                val controlBytes =
                    listOf(Http3StreamType.CONTROL.toInt()) +
                        frameBytes(clientSettings()) +
                        frameBytes(Http3Frame.GoAway(8))
                val peerControl =
                    peerStream(3, RecordingByteStream(listOf(dataChunk(controlBytes), Outcome.failed(End.PeerFinished))))
                val scope = FakeQuicConnection(ClientStreams().outgoing(), incoming = listOf(peerControl))

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())

                // Deterministic: the router reads the control stream's GOAWAY after SETTINGS and
                // updates the StateFlow; await the non-null value.
                assertEquals(8L, connection.goAway.filterNotNull().first())
            }
        }

    @Test
    fun request_streamingBody_writesHeadersThenEachDataFrame() =
        recordedTest {
            coroutineScope {
                val recording =
                    RecordingByteStream(
                        listOf(
                            dataChunk(frameBytes(Http3Frame.Headers(encodedFieldSection(listOf(QpackHeaderField(":status", "200")))))),
                            Outcome.failed(End.PeerFinished),
                        ),
                    )
                val scope = fakeScopeWithBidi(this, FakeStream(0, recording))
                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())

                val response =
                    connection.request(method = Method.Post, authority = Authority("h.test"), path = RequestTarget("/upload")) {
                        write(asciiBuffer("chunk-1"))
                        write(asciiBuffer("chunk-2"))
                    }
                assertEquals(200, response.status.code)
                response.close()

                // Request stream = HEADERS, then one DATA frame per write() call, in order.
                val written = bufferOf(recording.written)
                assertTrue(HandwrittenHttp3FrameCodec.decode(written, DecodeContext.Empty) is Http3Frame.Headers)
                val first = HandwrittenHttp3FrameCodec.decode(written, DecodeContext.Empty)
                val second = HandwrittenHttp3FrameCodec.decode(written, DecodeContext.Empty)
                assertTrue(first is Http3Frame.Data && second is Http3Frame.Data)
                assertEquals("chunk-1", (first as Http3Frame.Data).payload.let { it.readText(it.remaining()) })
                assertEquals("chunk-2", (second as Http3Frame.Data).payload.let { it.readText(it.remaining()) })
            }
        }

    // --- RFC 9114 §8.1 frame/stream-validation enforcement ------------------

    @Test
    fun request_dataFrameBeforeHeaders_throwsFrameUnexpected() =
        recordedTest {
            coroutineScope {
                // Response stream's first frame is DATA — invalid frame sequence (RFC 9114 §4.1).
                val recording =
                    RecordingByteStream(
                        listOf(dataChunk(frameBytes(Http3Frame.Data(asciiBuffer("oops")))), Outcome.failed(End.PeerFinished)),
                    )
                val scope = fakeScopeWithBidi(this, FakeStream(0, recording))
                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())

                val e =
                    assertFailsWith<Http3StreamException> {
                        connection.request(Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/")))
                    }
                assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, e.errorCode)
            }
        }

    @Test
    fun request_settingsOnRequestStream_throwsFrameUnexpected() =
        recordedTest {
            coroutineScope {
                // SETTINGS is a control-stream frame; on a request stream it's H3_FRAME_UNEXPECTED.
                val recording = RecordingByteStream(listOf(dataChunk(frameBytes(clientSettings())), Outcome.failed(End.PeerFinished)))
                val scope = fakeScopeWithBidi(this, FakeStream(0, recording))
                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())

                val e =
                    assertFailsWith<Http3StreamException> {
                        connection.request(Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/")))
                    }
                assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, e.errorCode)
            }
        }

    @Test
    fun response_unexpectedFrameInBody_throwsFrameUnexpected() =
        recordedTest {
            coroutineScope {
                // Valid HEADERS, then a stray SETTINGS in the body — H3_FRAME_UNEXPECTED on read.
                val responseBytes =
                    frameBytes(Http3Frame.Headers(encodedFieldSection(listOf(QpackHeaderField(":status", "200"))))) +
                        frameBytes(clientSettings())
                val recording = RecordingByteStream(listOf(dataChunk(responseBytes), Outcome.failed(End.PeerFinished)))
                val scope = fakeScopeWithBidi(this, FakeStream(0, recording))
                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())

                val response =
                    connection.request(
                        Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/")),
                    )
                assertEquals(200, response.status.code)
                val e =
                    assertFailsWith<Http3StreamException> {
                        response.body
                            .retainAll(64.MiB)
                            .orReturn { throw AssertionError("body: $it") }
                            .use { it.contiguous() }
                    }
                assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, e.errorCode)
                response.close()
            }
        }

    @Test
    fun control_duplicateSettings_abortsConnectionWithFrameUnexpected() =
        recordedTest {
            coroutineScope {
                // Control stream: SETTINGS then a second SETTINGS — H3_FRAME_UNEXPECTED (RFC 9114 §7.2.4).
                val controlBytes =
                    listOf(Http3StreamType.CONTROL.toInt()) + frameBytes(clientSettings()) + frameBytes(clientSettings())
                val peerControl =
                    peerStream(3, RecordingByteStream(listOf(dataChunk(controlBytes), Outcome.failed(End.PeerFinished))))
                val scope = FakeQuicConnection(ClientStreams().outgoing(), incoming = listOf(peerControl))

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                val e = withTimeout(5.seconds) { connection.awaitConnectionError() }
                assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, e.errorCode)
            }
        }

    @Test
    fun control_dataFrameOnControlStream_abortsConnectionWithFrameUnexpected() =
        recordedTest {
            coroutineScope {
                // Control stream: SETTINGS then a DATA frame — DATA is never valid on the control stream.
                val controlBytes =
                    listOf(Http3StreamType.CONTROL.toInt()) +
                        frameBytes(clientSettings()) +
                        frameBytes(Http3Frame.Data(asciiBuffer("x")))
                val peerControl =
                    peerStream(3, RecordingByteStream(listOf(dataChunk(controlBytes), Outcome.failed(End.PeerFinished))))
                val scope = FakeQuicConnection(ClientStreams().outgoing(), incoming = listOf(peerControl))

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                val e = withTimeout(5.seconds) { connection.awaitConnectionError() }
                assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, e.errorCode)
            }
        }

    @Test
    fun response_cancel_resetsStreamWithRequestCancelled() =
        recordedTest {
            coroutineScope {
                // Caller aborts the response instead of draining it — the request stream is reset
                // with H3_REQUEST_CANCELLED (RFC 9114 §4.1) rather than gracefully closed.
                val responseBytes =
                    frameBytes(Http3Frame.Headers(encodedFieldSection(listOf(QpackHeaderField(":status", "200"))))) +
                        frameBytes(Http3Frame.Data(asciiBuffer("partial")))
                val recording = RecordingByteStream(listOf(dataChunk(responseBytes), Outcome.failed(End.PeerFinished)))
                val scope = fakeScopeWithBidi(this, FakeStream(0, recording))
                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())

                val response =
                    connection.request(
                        Http3Request(method = Method.Get, authority = Authority("h.test"), path = RequestTarget("/")),
                    )
                assertEquals(200, response.status.code)
                response.cancel()
                // The request's FIN already ended our sending direction, so the cancel reaches the peer as STOP_SENDING.
                assertEquals(Http3ErrorCode.REQUEST_CANCELLED, recording.stopCode)
            }
        }

    @Test
    fun control_endsBeforeSettings_abortsWithClosedCriticalStream() =
        recordedTest {
            coroutineScope {
                // Control stream carries only its type prefix, then ends — the critical stream closed.
                val peerControl =
                    peerStream(
                        3,
                        RecordingByteStream(listOf(dataChunk(listOf(Http3StreamType.CONTROL.toInt())), Outcome.failed(End.PeerFinished))),
                    )
                val scope = FakeQuicConnection(ClientStreams().outgoing(), incoming = listOf(peerControl))

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                val e = withTimeout(5.seconds) { connection.awaitConnectionError() }
                assertEquals(Http3ErrorCode.CLOSED_CRITICAL_STREAM, e.errorCode)
            }
        }

    @Test
    fun aCleanEndIsAnswered_notWaitedOnForEver() =
        recordedTest {
            coroutineScope {
                val scope = FakeQuicConnection(ClientStreams().outgoing(), incoming = emptyList())

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                val end = withTimeout(5.seconds) { connection.awaitEnd() }
                assertIs<Http3ConnectionEnd.Ended>(end)
                assertNull(connection.connectionError)
            }
        }

    @Test
    fun aProtocolErrorIsTheEnd_notTheTransportClose() =
        recordedTest {
            coroutineScope {
                val peerControl =
                    peerStream(
                        3,
                        RecordingByteStream(listOf(dataChunk(listOf(Http3StreamType.CONTROL.toInt())), Outcome.failed(End.PeerFinished))),
                    )
                val scope = FakeQuicConnection(ClientStreams().outgoing(), incoming = listOf(peerControl))

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                val end = withTimeout(5.seconds) { connection.awaitEnd() }
                assertEquals(Http3ErrorCode.CLOSED_CRITICAL_STREAM, assertIs<Http3ConnectionEnd.ProtocolError>(end).error.errorCode)
            }
        }

    @Test
    fun control_duplicateSettingIdentifier_abortsWithSettingsError() =
        recordedTest {
            coroutineScope {
                // A single SETTINGS frame repeating one identifier — H3_SETTINGS_ERROR (RFC 9114 §7.2.4.1).
                val badSettings =
                    Http3Frame.Settings(
                        listOf(
                            Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 4096L),
                            Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L),
                        ),
                    )
                val scope = FakeQuicConnection(ClientStreams().outgoing(), incoming = listOf(peerControlStream(badSettings)))

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                val e = withTimeout(5.seconds) { connection.awaitConnectionError() }
                assertEquals(Http3ErrorCode.SETTINGS_ERROR, e.errorCode)
            }
        }

    @Test
    fun control_reservedHttp2SettingIdentifier_abortsWithSettingsError() =
        recordedTest {
            coroutineScope {
                // A reserved HTTP/2 setting id (0x02) — receipt MUST be H3_SETTINGS_ERROR (§7.2.4.1 / §11.2.2).
                val badSettings = Http3Frame.Settings(listOf(Http3Setting(0x02L, 1L)))
                val scope = FakeQuicConnection(ClientStreams().outgoing(), incoming = listOf(peerControlStream(badSettings)))

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                val e = withTimeout(5.seconds) { connection.awaitConnectionError() }
                assertEquals(Http3ErrorCode.SETTINGS_ERROR, e.errorCode)
            }
        }

    @Test
    fun control_reservedHttp2FrameType_abortsWithFrameUnexpected() =
        recordedTest {
            coroutineScope {
                // Control stream: SETTINGS then a reserved HTTP/2 frame type 0x02 (PRIORITY) with empty
                // body — receipt MUST be H3_FRAME_UNEXPECTED (RFC 9114 §7.1), not silently ignored.
                val controlBytes =
                    listOf(Http3StreamType.CONTROL.toInt()) + frameBytes(clientSettings()) + listOf(0x02, 0x00)
                val peerControl =
                    peerStream(3, RecordingByteStream(listOf(dataChunk(controlBytes), Outcome.failed(End.PeerFinished))))
                val scope = FakeQuicConnection(ClientStreams().outgoing(), incoming = listOf(peerControl))

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                val e = withTimeout(5.seconds) { connection.awaitConnectionError() }
                assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, e.errorCode)
            }
        }

    @Test
    fun control_greaseFrameType_isIgnored_andSettingsResolve() =
        recordedTest {
            coroutineScope {
                // Control stream: SETTINGS then a GREASE frame (type 0x21) — ignored (RFC 9114 §9), so
                // peerSettings still resolves and no connection error is raised.
                val controlBytes =
                    listOf(Http3StreamType.CONTROL.toInt()) +
                        frameBytes(clientSettings()) +
                        listOf(0x21, 0x01, 0xAA) // GREASE frame type 0x21, 1-byte payload
                val peerControl =
                    peerStream(3, RecordingByteStream(listOf(dataChunk(controlBytes), Outcome.failed(End.PeerFinished))))
                val scope = FakeQuicConnection(ClientStreams().outgoing(), incoming = listOf(peerControl))

                val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
                val settings = withTimeout(5.seconds) { connection.peerSettings() }
                assertEquals(ByteCount.ZERO, settings.qpackMaxTableCapacity, "GREASE frame ignored; SETTINGS parsed normally")
            }
        }

    private fun responseHeadStream(): RecordingByteStream {
        val fields = listOf(QpackHeaderField(":status", "200"))
        val size = QpackFieldSectionCodec.wireSize(fields, EncodeContext.Empty).min
        val section = FixtureBuffers.allocate(size)
        QpackFieldSectionCodec.encode(section, fields, EncodeContext.Empty)
        section.resetForRead()
        return RecordingByteStream(listOf(dataChunk(frameBytes(Http3Frame.Headers(section)))))
    }

    @Test
    fun aRequestWithoutABodyIsOneWriteThatAlsoEndsTheStream() =
        recordedTest {
            val requestStream = responseHeadStream()
            val scope =
                FakeQuicConnection(
                    ClientStreams().outgoing(),
                    incoming = listOf(peerControlStream(clientSettings())),
                    bidi = ArrayDeque(listOf(FakeStream(0, requestStream))),
                )
            val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())

            val response =
                connection.request(
                    Http3Request(method = Method.Get, authority = Authority("example.test"), path = RequestTarget("/")),
                )
            response.close()

            assertEquals(1, requestStream.sends.size, "sending calls for a request without a body: ${requestStream.sends}")
            assertIs<Sent.BytesAndFin>(requestStream.sends.single())
        }

    @Test
    fun aRequestWithABodyEndsTheStreamWithItsDataFrame() =
        recordedTest {
            val requestStream = responseHeadStream()
            val scope =
                FakeQuicConnection(
                    ClientStreams().outgoing(),
                    incoming = listOf(peerControlStream(clientSettings())),
                    bidi = ArrayDeque(listOf(FakeStream(0, requestStream))),
                )
            val connection = bootstrapClient(this, scope, TransportConfig.Default.leaked())
            val body = FixtureBuffers.allocate(5.bytes)
            repeat(5) { body.writeByte(7) }
            body.resetForRead()

            val response =
                connection.request(
                    Http3Request(
                        method = Method.Post,
                        authority = Authority("example.test"),
                        path = RequestTarget("/"),
                        body = RequestBody.Bytes(body),
                    ),
                )
            response.close()

            assertEquals(2, requestStream.sends.size, "sending calls for a request with a body: ${requestStream.sends}")
            assertIs<Sent.Bytes>(requestStream.sends[0])
            // The DATA frame: type, length, then the five body bytes.
            assertEquals(Sent.BytesAndFin(2 + 5), requestStream.sends[1])
        }
}
