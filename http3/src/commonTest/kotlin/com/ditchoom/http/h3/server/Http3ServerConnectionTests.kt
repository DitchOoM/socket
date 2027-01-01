@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3.server

import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.Trailers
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
import com.ditchoom.http.h3.PeerSees
import com.ditchoom.http.h3.QpackDecoderDriver
import com.ditchoom.http.h3.QpackDecoderInstruction
import com.ditchoom.http.h3.QpackDecoderInstructionCodec
import com.ditchoom.http.h3.QpackEncoderDriver
import com.ditchoom.http.h3.QpackEncoderInstruction
import com.ditchoom.http.h3.QpackEncoderInstructionCodec
import com.ditchoom.http.h3.QpackFieldSectionCodec
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.SilentThenSpeakingStream
import com.ditchoom.http.h3.StalledStream
import com.ditchoom.http.h3.StreamEnding
import com.ditchoom.http.h3.client.Http3ConnectionTests
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.pairs
import com.ditchoom.http.h3.peerStream
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.io.retainAll
import com.ditchoom.io.testkit.buffer
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Interleaving
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.Urgency
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Phase 2 (STEP 1) of the H3/QPACK conformance plan: a **deterministic, error-paths-first** corpus over
 * the **server** [Http3ServerConnection], the production counterpart to the client cases in
 * [Http3ConnectionTests]. Each test scripts a peer (client) control or request stream over a
 * [FakeQuicConnection] and asserts the EXACT RFC 9114 §8.1 outcome the server puts on the wire — a typed
 * [Http3ErrorCode] on its CONNECTION_CLOSE (errors stay typed, never strings) — or that a
 * GREASE/legal construct is accepted with no connection error.
 *
 * RFC map: control stream framing §6.2.1 / §7.2.4; SETTINGS rules §7.2.4.1; reserved-HTTP2 frames §7.1 /
 * §11.2.1; request-stream framing §4.1; GREASE/unknown-is-ignored §9.
 */
class Http3ServerConnectionTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    // --- byte helpers -------------------------------------------------------

    private fun frameBytes(frame: Http3Frame): List<Int> {
        val buf = FixtureBuffers.allocate(256.bytes)
        HandwrittenHttp3FrameCodec.encode(buf, frame, EncodeContext.Empty)
        buf.resetForRead()
        return (0 until buf.remaining()).map { buf.readByte().toInt() and 0xFF }
    }

    private fun settings(vararg entries: Http3Setting): Http3Frame.Settings = Http3Frame.Settings(entries.toList())

    private fun clientSettings(): Http3Frame.Settings =
        settings(
            Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L),
            Http3Setting(Http3SettingId.QPACK_BLOCKED_STREAMS, 0L),
        )

    private fun dataChunk(bytes: List<Int>): Outcome<ReadBuffer, Failure> {
        val buf = FixtureBuffers.allocate((bytes.size.coerceAtLeast(1)).bytes)
        for (b in bytes) buf.writeByte(b.toByte())
        buf.resetForRead()
        return Outcome.ok(buf)
    }

    private fun asciiBuffer(text: String): ReadBuffer {
        val buf = FixtureBuffers.allocate((text.length.coerceAtLeast(1)).bytes)
        buf.writeText(text)
        buf.resetForRead()
        return buf
    }

    private fun encodedFieldSection(fields: List<QpackHeaderField>): ReadBuffer {
        val size = QpackFieldSectionCodec.wireSize(fields, EncodeContext.Empty).min
        val buf = FixtureBuffers.allocate(size.coerceAtLeast(1.bytes))
        QpackFieldSectionCodec.encode(buf, fields, EncodeContext.Empty)
        buf.resetForRead()
        return buf
    }

    private fun rawBuffer(bytes: List<Int>): ReadBuffer {
        val buf = FixtureBuffers.allocate((bytes.size.coerceAtLeast(1)).bytes)
        for (b in bytes) buf.writeByte(b.toByte())
        buf.resetForRead()
        return buf
    }

    /** A valid GET request HEADERS frame (pseudo-headers in RFC 9114 §4.3.1 order). */
    private fun requestHeadersFrame(): Http3Frame.Headers =
        Http3Frame.Headers(
            encodedFieldSection(
                listOf(
                    QpackHeaderField(":method", "GET"),
                    QpackHeaderField(":scheme", "https"),
                    QpackHeaderField(":authority", "h.test"),
                    QpackHeaderField(":path", "/"),
                ),
            ),
        )

    /**
     * A peer (client-initiated, unidirectional id 2) control stream: 0x00 prefix, then [trailing] bytes,
     * then [endsWith] — by default the connection going away under it, the only way a conformant
     * client's control stream ends.
     */
    private fun clientControl(
        trailing: List<Int>,
        endsWith: StreamEnding = StreamEnding.ConnectionGone(),
    ): QuicIncomingStream =
        peerStream(
            2,
            RecordingByteStream(listOf(dataChunk(listOf(Http3StreamType.CONTROL.toInt()) + trailing)), endsWith),
        )

    /**
     * A **conformant** client control stream: 0x00 prefix, then [trailing], then it stays open — "The
     * sender MUST NOT close the control stream" (RFC 9114 §6.2.1). Use this wherever the control stream
     * is scenery rather than the subject: since #530 one that FINs while the connection is live is itself
     * a connection error, and `H3_CLOSED_CRITICAL_STREAM` would win the race to be the error under test.
     */
    private fun openClientControl(trailing: List<Int>): QuicIncomingStream =
        peerStream(2, OpenCriticalStream(listOf(Http3StreamType.CONTROL.toInt()) + trailing))

    /** A peer (client-initiated, unidirectional) uni stream carrying only its [type] prefix, then [endsWith]. */
    private fun clientUniStream(
        id: Long,
        type: Long,
        endsWith: StreamEnding = StreamEnding.ConnectionGone(),
    ): QuicIncomingStream =
        peerStream(
            id,
            RecordingByteStream(listOf(dataChunk(listOf(type.toInt()))), endsWith),
        )

    /** A peer (client-initiated, bidirectional id 0) request stream carrying [bytes] then FIN. */
    private fun clientRequest(bytes: List<Int>): QuicIncomingStream =
        peerStream(0, RecordingByteStream(listOf(dataChunk(bytes), Outcome.failed(End.PeerFinished))))

    // --- test doubles -------------------------------------------------------

    /** A [OwnedStream] that records everything written and replays a scripted read sequence. */
    private class RecordingByteStream(
        readScript: List<Outcome<ReadBuffer, Failure>> = emptyList(),
        private val endsWith: StreamEnding = StreamEnding.PeerFin,
    ) : OwnedStream,
        PeerSees {
        val written = mutableListOf<Int>()
        private val reads = ArrayDeque(readScript)
        var closed = false
            private set
        var resetCode: Long? = null
            private set

        /** The application error code of the endpoint's STOP_SENDING, or null if it never stopped reading. */
        var stopCode: Long? = null
            private set

        /** Whether the endpoint's FIN followed what it wrote. */
        var finished = false
            private set

        override val isOpen: Boolean get() = !closed
        override val readPolicy: Deadline = Deadline.Within(15.seconds)
        override val writePolicy: Deadline = Deadline.Within(15.seconds)

        override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> = reads.removeFirstOrNull() ?: endsWith.read()

        override suspend fun writeAvailable(
            buffer: ReadBuffer,
            deadline: Duration,
        ): WriteResult {
            val n = buffer.remaining()
            repeat(n) { written += buffer.readByte().toInt() and 0xFF }
            return WriteResult.Wrote.of(n, 0)
        }

        override fun written(
            bytes: ReadBuffer,
            fin: Boolean,
        ) {
            repeat(bytes.remaining()) { written += bytes.readByte().toInt() and 0xFF }
            if (fin) finished = true
        }

        override fun finished() {
            finished = true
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

    /** The server's own outgoing uni streams (control, and QPACK enc/dec when dynamic) — server-initiated. */
    private fun serverOutgoing(): ArrayDeque<QuicSendStream> = ServerStreams().outgoing()

    /** The three server uni streams [Http3ServerConnection.serve] opens, with recording delegates exposed. */
    private class ServerStreams {
        val control = RecordingByteStream()
        val qpackEncoder = RecordingByteStream()
        val qpackDecoder = RecordingByteStream()

        fun outgoing(): ArrayDeque<QuicSendStream> =
            ArrayDeque(
                listOf(
                    FakeSend(3, control),
                    FakeSend(7, qpackEncoder),
                    FakeSend(11, qpackDecoder),
                ),
            )
    }

    /**
     * Run [Http3ServerConnection.serve] over the scripted [incoming] streams to completion (every test
     * double's reads are finite, so the server's stream router and its per-stream handler coroutines all
     * finish on their own and the enclosing [coroutineScope] joins them), then run [assertions] against
     * the scope — at which point any connection abort has already been recorded.
     */
    private fun runServer(
        incoming: List<QuicIncomingStream>,
        qpackCapacity: Long = 0,
        config: TransportConfig = TransportConfig.Default.leaked(),
        onRequest: suspend Http3ServerExchange.() -> Responded = { respond(h3Head(Status(200))) },
        assertions: suspend (FakeQuicConnection) -> Unit,
    ): TestResult = runServer(incoming.asFlow(), qpackCapacity, config, onRequest, assertions)

    /** [runServer] over a flow of peer streams, for a test that needs a stream to arrive at a chosen virtual time. */
    private fun runServer(
        incoming: Flow<QuicIncomingStream>,
        qpackCapacity: Long = 0,
        config: TransportConfig = TransportConfig.Default.leaked(),
        onRequest: suspend Http3ServerExchange.() -> Responded = { respond(h3Head(Status(200))) },
        assertions: suspend (FakeQuicConnection) -> Unit,
    ): TestResult =
        recordedTest {
            lateinit var scope: FakeQuicConnection
            coroutineScope {
                scope = FakeQuicConnection(serverOutgoing(), incoming)
                serverOver(this, scope, config, qpackCapacity, onRequest = onRequest).serve()
            }
            assertions(scope)
        }

    /** The server role over [connection] in [scope], as [serveHttp3] runs it. */
    private fun serverOver(
        scope: CoroutineScope,
        connection: FakeQuicConnection,
        config: TransportConfig,
        qpackCapacity: Long,
        options: Http3Told = Http3Told(),
        onRequest: suspend Http3ServerExchange.() -> Responded,
    ): Http3ServerConnection =
        config
            // The handlers in the test's own steps, as everything else of it.
            .withWorkers(scope.coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
            .let { Http3ServerConnection(scope, QuicLink(connection, it), it, qpackCapacity.bytes, onRequest, options = options) }

    private suspend fun FakeQuicConnection.awaitCloseCode(): Long = withTimeout(5.seconds) { closeErrorCode.await() }

    // === Control stream framing (RFC 9114 §6.2.1 / §7.2.4) ===================

    @Test
    fun control_firstFrameNotSettings_isMissingSettings(): TestResult =
        // First control frame is GOAWAY, not SETTINGS ⇒ H3_MISSING_SETTINGS (§6.2.1).
        runServer(listOf(clientControl(frameBytes(Http3Frame.GoAway(0))))) { scope ->
            assertEquals(Http3ErrorCode.MISSING_SETTINGS, scope.awaitCloseCode())
        }

    @Test
    fun control_endsBeforeSettings_isClosedCriticalStream(): TestResult =
        // The control stream carries only its type prefix, then FINs ⇒ H3_CLOSED_CRITICAL_STREAM (§6.2.1).
        runServer(listOf(clientControl(emptyList(), endsWith = StreamEnding.PeerFin))) { scope ->
            assertEquals(Http3ErrorCode.CLOSED_CRITICAL_STREAM, scope.awaitCloseCode())
        }

    @Test
    fun control_validSettings_isAccepted(): TestResult =
        // A well-formed SETTINGS-first control stream is accepted — no connection error.
        runServer(listOf(clientControl(frameBytes(clientSettings())))) { scope ->
            assertFalse(scope.closeErrorCode.isCompleted, "a valid control stream must not abort the connection")
        }

    @Test
    fun control_ourOwnBugReadingIt_isNoViolation_itClosesWithInternalErrorAndIsThrown(): TestResult =
        recordedTest {
            val bug = IllegalStateException("a control-stream buffer read after it was released")
            val settings = dataChunk(frameBytes(clientSettings())).buffer()
            val control =
                peerStream(
                    2,
                    RecordingByteStream(
                        listOf(dataChunk(listOf(Http3StreamType.CONTROL.toInt())), Outcome.ok(PlantedRead(settings, bug))),
                        StreamEnding.ConnectionGone(),
                    ),
                )
            val fake = FakeQuicConnection(serverOutgoing(), listOf(control).asFlow())
            val thrown =
                runCatching {
                    coroutineScope { serverOver(this, fake, TransportConfig.Default.leaked(), 0) { respond(h3Head(Status(200))) }.serve() }
                }.exceptionOrNull()
            assertIs<IllegalStateException>(thrown, "the bug, never a violation wrapping it")
            assertTrue(thrown === bug || thrown.cause === bug, "the bug, to whoever serves the connection: $thrown")
            assertEquals(Http3ErrorCode.INTERNAL_ERROR, fake.awaitCloseCode())
        }

    /** Bytes whose reads throw [bug] once a frame codec moves through them: a use-after-release on our side. */
    private class PlantedRead(
        inner: ReadBuffer,
        private val bug: Throwable,
    ) : ReadBuffer by inner {
        override fun readByte(): Byte = throw bug

        override fun position(newPosition: Int): Unit = throw bug
    }

    // === Critical stream creation (RFC 9114 §6.2 / RFC 9204 §4.2) ===========

    @Test
    fun control_secondInstance_isStreamCreationError(): TestResult =
        // §6.2: one control stream per peer. The first carries valid SETTINGS, so the abort can only be
        // the duplicate rather than a framing error wearing its name.
        runServer(
            listOf(
                clientControl(frameBytes(clientSettings())),
                clientUniStream(id = 6, type = Http3StreamType.CONTROL),
            ),
        ) { scope ->
            assertEquals(Http3ErrorCode.STREAM_CREATION_ERROR, scope.awaitCloseCode())
        }

    @Test
    fun qpackEncoderStream_secondInstance_isStreamCreationError(): TestResult =
        // RFC 9204 §4.2: one QPACK encoder stream per peer. The server routes each uni stream in its own
        // coroutine, so a second one would put two of them into QpackDecoderDriver.applyEncoderInstruction —
        // which captures the table's insert count under one lock and reports it under another, safe only
        // while a single coroutine feeds it.
        runServer(
            listOf(
                clientControl(frameBytes(clientSettings())),
                clientUniStream(id = 6, type = Http3StreamType.QPACK_ENCODER),
                clientUniStream(id = 10, type = Http3StreamType.QPACK_ENCODER),
            ),
            qpackCapacity = 4096,
        ) { scope ->
            assertEquals(Http3ErrorCode.STREAM_CREATION_ERROR, scope.awaitCloseCode())
        }

    @Test
    fun qpackDecoderStream_secondInstance_isStreamCreationError(): TestResult =
        runServer(
            listOf(
                clientControl(frameBytes(clientSettings())),
                clientUniStream(id = 6, type = Http3StreamType.QPACK_DECODER),
                clientUniStream(id = 10, type = Http3StreamType.QPACK_DECODER),
            ),
            qpackCapacity = 4096,
        ) { scope ->
            assertEquals(Http3ErrorCode.STREAM_CREATION_ERROR, scope.awaitCloseCode())
        }

    @Test
    fun oneOfEachCriticalStream_isAccepted(): TestResult =
        // The other half of the rule, and the regression this guard could plausibly cause: a conformant
        // peer opens exactly one of each, and all three must still be read rather than closed on.
        runServer(
            listOf(
                clientControl(frameBytes(clientSettings())),
                clientUniStream(id = 6, type = Http3StreamType.QPACK_ENCODER),
                clientUniStream(id = 10, type = Http3StreamType.QPACK_DECODER),
            ),
            qpackCapacity = 4096,
        ) { scope ->
            assertFalse(scope.closeErrorCode.isCompleted, "one of each critical stream is exactly what a peer must open")
        }

    @Test
    fun repeatedReservedUniStreams_areNotACriticalStreamDuplicate(): TestResult =
        // Only the three critical types are once-per-peer; reserved/GREASE uni streams (§6.2.3) repeat
        // legitimately and are drained. Keying the check on a raw stream type would close on a
        // conformant peer.
        runServer(
            listOf(
                clientControl(frameBytes(clientSettings())),
                clientUniStream(id = 6, type = 0x21),
                clientUniStream(id = 10, type = 0x21),
            ),
        ) { scope ->
            assertFalse(scope.closeErrorCode.isCompleted, "reserved uni streams may repeat")
        }

    @Test
    fun qpackDecoderStreamWithNoEncoderYet_isReadRatherThanSpun(): TestResult =
        recordedTest {
            // The decoder-stream loop used to read `serverEncoder?.process(reader.next() ?: break)`. A safe
            // call does not evaluate its argument when the receiver is null, so with no encoder the loop
            // read nothing, suspended nowhere, and spun at 100% CPU for the life of the connection —
            // measured at 641s of CPU on one coroutine before this was found. A *conformant* client gets
            // there: RFC 9204 §4.2 has both endpoints open a decoder stream, and one advertising
            // QPACK_MAX_TABLE_CAPACITY: 0 (as `clientSettings()` does) leaves the server no encoder to
            // hand the instructions to.
            //
            // Watchdog rather than a plain assertion: an uninterruptible spin cannot be cancelled, so
            // `withTimeout` around it would wait for a body that never completes, and the sibling tests
            // covering this path would hang the job rather than fail it. Awaiting a *separate* deferred
            // fails in seconds instead. The regressed loop then leaks one busy thread for the rest of the
            // run, which is the price of failing fast — and on a single-threaded platform (JS/wasm) even
            // this degrades to a hang, because there is no second thread to notice.
            val served = CompletableDeferred<Unit>()
            val detached = CoroutineScope(Dispatchers.Default)
            detached.launch {
                // coroutineScope, because `serve()` returns as soon as the stream flow completes and does
                // NOT join the per-stream handlers it launched — the spin lives in one of those, so
                // completing on `serve()` alone would report success while a handler burned a core.
                coroutineScope {
                    val scope =
                        FakeQuicConnection(
                            serverOutgoing(),
                            listOf(
                                clientControl(frameBytes(clientSettings())),
                                clientUniStream(id = 6, type = Http3StreamType.QPACK_DECODER),
                            ).asFlow(),
                        )
                    serverOver(
                        this,
                        scope,
                        TransportConfig.Default.leaked(),
                        qpackCapacity = 4096,
                        onRequest = { respond(h3Head(Status(200))) },
                    ).serve()
                }
                served.complete(Unit)
            }

            // On Dispatchers.Default, not the test dispatcher: `runTest`'s clock is virtual, so a timeout
            // measured there elapses instantly and this would report a spin on every run, bug or not.
            val finished = withContext(Dispatchers.Default) { withTimeoutOrNull(10.seconds) { served.await() } }

            detached.cancel() // best-effort: a spin ignores cancellation, which is the point of the watchdog
            assertNotNull(finished, "the decoder stream was never read to end-of-stream — the loop is spinning")
        }

    @Test
    fun control_duplicateSettingIdentifier_isSettingsError(): TestResult =
        // The same setting id twice in one SETTINGS frame ⇒ H3_SETTINGS_ERROR (§7.2.4.1).
        runServer(
            listOf(
                clientControl(
                    frameBytes(
                        settings(
                            Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 4096L),
                            Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L),
                        ),
                    ),
                ),
            ),
        ) { scope ->
            assertEquals(Http3ErrorCode.SETTINGS_ERROR, scope.awaitCloseCode())
        }

    @Test
    fun control_reservedHttp2SettingIdentifier_isSettingsError(): TestResult =
        // A reserved HTTP/2 setting id (0x02) ⇒ H3_SETTINGS_ERROR (§7.2.4.1 / §11.2.2).
        runServer(listOf(clientControl(frameBytes(settings(Http3Setting(0x02L, 1L)))))) { scope ->
            assertEquals(Http3ErrorCode.SETTINGS_ERROR, scope.awaitCloseCode())
        }

    @Test
    fun control_secondSettingsFrame_isFrameUnexpected(): TestResult =
        // SETTINGS may appear once, as the first frame; a second is H3_FRAME_UNEXPECTED (§7.2.4).
        runServer(listOf(clientControl(frameBytes(clientSettings()) + frameBytes(clientSettings())))) { scope ->
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, scope.awaitCloseCode())
        }

    @Test
    fun control_pushPromiseOnControlStream_isFrameUnexpected(): TestResult =
        // PUSH_PROMISE (type 0x05) is a request-stream frame; on the control stream ⇒ H3_FRAME_UNEXPECTED
        // (§7.2.5). Raw bytes: type 0x05, Length 1, body = Push ID varint 0x00 (empty field section).
        runServer(listOf(clientControl(frameBytes(clientSettings()) + listOf(0x05, 0x01, 0x00)))) { scope ->
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, scope.awaitCloseCode())
        }

    @Test
    fun control_dataFrameOnControlStream_isFrameUnexpected(): TestResult =
        // DATA is a request-stream frame; on the control stream ⇒ H3_FRAME_UNEXPECTED (§4.1).
        runServer(listOf(clientControl(frameBytes(clientSettings()) + frameBytes(Http3Frame.Data(asciiBuffer("x")))))) { scope ->
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, scope.awaitCloseCode())
        }

    @Test
    fun control_reservedHttp2FrameType_isFrameUnexpected(): TestResult =
        // A reserved HTTP/2 frame type (0x02 PRIORITY, empty body) after SETTINGS ⇒ H3_FRAME_UNEXPECTED
        // (§7.1) — distinct from GREASE, which is ignored.
        runServer(listOf(clientControl(frameBytes(clientSettings()) + listOf(0x02, 0x00)))) { scope ->
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, scope.awaitCloseCode())
        }

    @Test
    fun control_greaseFrameAfterSettings_isIgnored(): TestResult =
        // A GREASE frame type (0x21) after SETTINGS is ignored (§9) — no connection error.
        runServer(listOf(clientControl(frameBytes(clientSettings()) + listOf(0x21, 0x01, 0xAA)))) { scope ->
            assertFalse(scope.closeErrorCode.isCompleted, "a GREASE control frame must be ignored, not abort")
        }

    @Test
    fun control_headersFrameOnControlStream_isFrameUnexpected(): TestResult =
        // HEADERS (type 0x01) is a request-stream frame; on the control stream ⇒ H3_FRAME_UNEXPECTED (§7.2.2).
        runServer(listOf(clientControl(frameBytes(clientSettings()) + frameBytes(requestHeadersFrame())))) { scope ->
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, scope.awaitCloseCode())
        }

    @Test
    fun control_settingsFrameStoppingMidParameter_isFrameError(): TestResult =
        // SETTINGS (0x04) of 2 bytes: an identifier (0x01), then a value whose 2-byte varint (0x40) is cut by the frame's end ⇒
        // H3_FRAME_ERROR (§7.1: a frame that does not contain whole fields).
        runServer(listOf(clientControl(listOf(0x04, 0x02, 0x01, 0x40)))) { scope ->
            assertEquals(Http3ErrorCode.FRAME_ERROR, scope.awaitCloseCode())
        }

    @Test
    fun control_greaseSettingThenAReservedHttp2Identifier_isSettingsError(): TestResult =
        // A reader that stops at the first identifier it does not know never reaches the reserved HTTP/2 one behind it:
        // GREASE (0x21), then 0x02, in one SETTINGS frame ⇒ H3_SETTINGS_ERROR (§7.2.4.1).
        runServer(
            listOf(clientControl(frameBytes(settings(Http3Setting(0x21L, 1L), Http3Setting(0x02L, 1L))))),
        ) { scope ->
            assertEquals(Http3ErrorCode.SETTINGS_ERROR, scope.awaitCloseCode())
        }

    @Test
    fun control_unknownFrameOf40000Bytes_isSkippedWhole_andTheNextFrameIsRead(): TestResult =
        // An unknown frame type (0x21) of 40000 bytes (varint 0x80009C40) is ignored however long (§7.2.8). The proof it was
        // read to its end and not abandoned: a second SETTINGS behind it is read and refused as H3_FRAME_UNEXPECTED.
        runServer(
            listOf(
                clientControl(
                    frameBytes(clientSettings()) + listOf(0x21, 0x80, 0x00, 0x9C, 0x40) + List(40_000) { 0xAA } +
                        frameBytes(clientSettings()),
                ),
            ),
        ) { scope ->
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, scope.awaitCloseCode())
        }

    @Test
    fun control_maxPushIdAfterSettings_isAccepted(): TestResult =
        // MAX_PUSH_ID is client→server (§7.2.7) and legal on the control stream — assert no abort; it is then ignored.
        runServer(listOf(clientControl(frameBytes(clientSettings()) + frameBytes(Http3Frame.MaxPushId(8))))) { scope ->
            assertFalse(scope.closeErrorCode.isCompleted, "MAX_PUSH_ID from the client is legal on its control stream")
        }

    @Test
    fun control_cancelPushForAPushNeverPromisedIsAnIdError(): TestResult =
        // CANCEL_PUSH naming a push id this server never promised (it promises none) is H3_ID_ERROR (§7.2.3), even after
        // the client granted credit with MAX_PUSH_ID.
        runServer(
            listOf(
                clientControl(frameBytes(clientSettings()) + frameBytes(Http3Frame.MaxPushId(8)) + frameBytes(Http3Frame.CancelPush(0))),
            ),
        ) { scope ->
            assertEquals(Http3ErrorCode.ID_ERROR, scope.awaitCloseCode())
        }

    // === Request stream framing (RFC 9114 §4.1 / §7.1 / §9) =================

    @Test
    fun request_malformedMessage_whoseResetFailsOtherThanGone_surfacesThatFailure(): TestResult =
        recordedTest {
            // reactToRequestError's reset is best effort only against a stream or connection already gone. A malformed
            // request (no :method, H3_MESSAGE_ERROR, stream-scoped) whose reset fails any other way is our bug: it must
            // reach whoever serves the stream, not be swallowed.
            val bug = IllegalStateException("the stream's send side was released twice")
            val headers =
                Http3Frame.Headers(
                    encodedFieldSection(
                        listOf(
                            QpackHeaderField(":scheme", "https"),
                            QpackHeaderField(":authority", "h.test"),
                            QpackHeaderField(":path", "/"),
                        ),
                    ),
                )
            val request = ResetThrows(RecordingByteStream(listOf(dataChunk(frameBytes(headers)), Outcome.failed(End.PeerFinished))), bug)
            val fake = FakeQuicConnection(serverOutgoing(), listOf(peerStream(0, request)))
            val thrown =
                runCatching {
                    coroutineScope { serverOver(this, fake, TransportConfig.Default.leaked(), 0) { respond(h3Head(Status(200))) }.serve() }
                }.exceptionOrNull()
            assertNotNull(thrown, "a reset that failed with our own bug must not be swallowed")
            assertTrue(thrown === bug || thrown.cause === bug, "the bug itself: $thrown")
            assertEquals(Http3ErrorCode.MESSAGE_ERROR, request.resetAsked, "sanity: the stream-scoped MESSAGE_ERROR reset was tried")
        }

    /** A peer stream whose RESET_STREAM fails with [bug]: a reset that is neither done nor the stream already gone. */
    private class ResetThrows(
        inner: RecordingByteStream,
        private val bug: Throwable,
    ) : OwnedStream by inner,
        PeerSees {
        var resetAsked: Long? = null
            private set

        override fun reset(code: Long) {
            resetAsked = code
            throw bug
        }
    }

    @Test
    fun request_reservedHttp2FrameBeforeHeaders_isFrameUnexpected(): TestResult =
        // A reserved HTTP/2 frame (0x02) as the request's first frame ⇒ H3_FRAME_UNEXPECTED (§7.1).
        runServer(listOf(clientRequest(listOf(0x02, 0x00)))) { scope ->
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, scope.awaitCloseCode())
        }

    @Test
    fun request_dataFrameBeforeHeaders_isFrameUnexpected(): TestResult =
        // DATA before any HEADERS on a request stream is an invalid sequence ⇒ H3_FRAME_UNEXPECTED (§4.1).
        runServer(listOf(clientRequest(frameBytes(Http3Frame.Data(asciiBuffer("oops")))))) { scope ->
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, scope.awaitCloseCode())
        }

    @Test
    fun request_greaseFrameBeforeHeaders_isIgnored_andRequestHandled(): TestResult {
        // A GREASE frame (0x21) before HEADERS is ignored (§9): the request still parses + is handled.
        val handledPath = CompletableDeferred<String>()
        return runServer(
            listOf(clientRequest(listOf(0x21, 0x01, 0xAA) + frameBytes(requestHeadersFrame()))),
            onRequest = {
                handledPath.complete(request.head.target.text)
                respond(h3Head(Status(200)))
            },
        ) { scope ->
            assertTrue(handledPath.isCompleted, "GREASE-before-HEADERS must be skipped and the request handled")
            assertEquals("/", withTimeout(5.seconds) { handledPath.await() })
            assertFalse(scope.closeErrorCode.isCompleted, "a GREASE request frame must not abort the connection")
        }
    }

    /**
     * A connection that ended before the server opened its control stream (a client that closed right after its
     * handshake) is an ordinary end for the server role: serve returns how it ended, and raises nothing.
     */
    @Test
    fun aConnectionThatEndsBeforeTheControlStreamOpensIsAnOrdinaryEnd() =
        recordedTest {
            val end = QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError)
            val connection = FakeQuicConnection(opens = FakeQuicConnection.Opens.Ended(end))
            val served =
                coroutineScope {
                    serverOver(
                        this,
                        connection,
                        TransportConfig.Default.leaked(),
                        0,
                        onRequest = { respond(h3Head(Status(200))) },
                    ).serve()
                }
            assertEquals<QuicConnectionEnd>(end, served)
        }

    /**
     * This server advertises no Extended CONNECT (RFC 9220) and serves no protocol over CONNECT, WebTransport
     * included: a CONNECT carrying `:protocol` reaches no handler and is answered `501`, its FIN on the response.
     */
    @Test
    fun anExtendedConnectIsAnswered501AndEndsTheStream(): TestResult {
        val handled = CompletableDeferred<String>()
        val connect =
            RecordingByteStream(
                listOf(
                    dataChunk(
                        frameBytes(
                            Http3Frame.Headers(
                                encodedFieldSection(
                                    listOf(
                                        QpackHeaderField(":method", "CONNECT"),
                                        QpackHeaderField(":protocol", "webtransport"),
                                        QpackHeaderField(":scheme", "https"),
                                        QpackHeaderField(":authority", "h.test"),
                                        QpackHeaderField(":path", "/wt"),
                                    ),
                                ),
                            ),
                        ),
                    ),
                    Outcome.failed(End.PeerFinished),
                ),
            )
        return runServer(listOf(peerStream(0, connect)), onRequest = {
            handled.complete(request.head.target.text)
            respond(h3Head(Status.Ok))
        }) { scope ->
            assertFalse(handled.isCompleted, "an Extended CONNECT reached the request handler")
            val frame = HandwrittenHttp3FrameCodec.decode(rawBuffer(connect.written), DecodeContext.Empty)
            val fields = QpackFieldSectionCodec.decode(assertIs<Http3Frame.Headers>(frame).encodedFieldSection, DecodeContext.Empty)
            assertEquals("501", fields.single { it.name == ":status" }.value)
            assertTrue(connect.finished, "the 501 ends the stream")
            assertFalse(scope.closeErrorCode.isCompleted, "a refused CONNECT is not a connection error")
        }
    }

    @Test
    fun request_reservedHttp2FrameInBody_isFrameUnexpected(): TestResult =
        // A reserved HTTP/2 frame (0x02) in the request body ⇒ H3_FRAME_UNEXPECTED (§7.1) when the handler
        // reads the body. (Without hardening this was silently ignored as an unknown frame.)
        runServer(
            listOf(clientRequest(frameBytes(requestHeadersFrame()) + listOf(0x02, 0x00))),
            onRequest = {
                request.body
                    .retainAll(64.MiB)
                    .orReturn { throw AssertionError("body: $it") }
                    .use { it.contiguous() }
                respond(h3Head(Status.Ok))
            },
        ) { scope ->
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, scope.awaitCloseCode())
        }

    @Test
    fun request_trailersAfterData_areSurfacedOnceTheBodyWasRead(): TestResult {
        // HEADERS, DATA("hi"), then a trailing HEADERS section: the body ends where the trailers begin (RFC 9114 §4.1).
        val seen = CompletableDeferred<Pair<String, List<Pair<String, String>>>>()
        return runServer(
            listOf(
                clientRequest(
                    frameBytes(requestHeadersFrame()) +
                        frameBytes(Http3Frame.Data(asciiBuffer("hi"))) +
                        frameBytes(Http3Frame.Headers(encodedFieldSection(listOf(QpackHeaderField("x-trailer", "done"))))),
                ),
            ),
            onRequest = {
                assertIs<Trailers.NotReached>(request.trailers())
                val text =
                    request.body
                        .retainAll(64.MiB)
                        .orReturn { throw AssertionError("body: $it") }
                        .use { all -> all.contiguous().let { it.readText(it.remaining()) } }
                seen.complete(text to assertIs<Trailers.Received>(request.trailers()).fields.pairs())
                respond(h3Head(Status.Ok))
            },
        ) { scope ->
            assertEquals("hi" to listOf("x-trailer" to "done"), withTimeout(5.seconds) { seen.await() })
            assertFalse(scope.closeErrorCode.isCompleted, "trailers after data are no violation")
        }
    }

    @Test
    fun request_reservedHttp2FrameInBody_unreadByHandler_isFrameUnexpected(): TestResult =
        // Same violation but the handler returns WITHOUT reading the body — the framework's body drain
        // must still surface it as a connection error (the drain path no longer swallows it).
        runServer(
            listOf(clientRequest(frameBytes(requestHeadersFrame()) + listOf(0x02, 0x00))),
            onRequest = { respond(h3Head(Status(200))) },
        ) { scope ->
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, scope.awaitCloseCode())
        }

    @Test
    fun request_malformedFrame_isFrameError(): TestResult =
        // A malformed first frame — DATA (type 0x00) with a Length varint above Int.MAX — ⇒ H3_FRAME_ERROR
        // (§7.1), a CONNECTION error (was wrongly demoted to a stream reset before reactToRequestError
        // gained the FRAME_ERROR arm).
        runServer(listOf(clientRequest(listOf(0x00, 0xC0, 0x00, 0x00, 0x00, 0x80, 0x00, 0x00, 0x00)))) { scope ->
            assertEquals(Http3ErrorCode.FRAME_ERROR, scope.awaitCloseCode())
        }

    @Test
    fun request_malformedQpackHeaders_isQpackDecompressionFailed(): TestResult =
        // A HEADERS frame whose field section is a QPACK dynamic index into an empty table (0x00 0x00 0x80)
        // ⇒ H3_QPACK_DECOMPRESSION_FAILED (RFC 9204 §2.2), a CONNECTION error. The static codec throws a
        // raw DecodeException that decodeSection now types, and reactToRequestError now aborts on it.
        runServer(listOf(clientRequest(frameBytes(Http3Frame.Headers(rawBuffer(listOf(0x00, 0x00, 0x80))))))) { scope ->
            assertEquals(Http3ErrorCode.QPACK_DECOMPRESSION_FAILED, scope.awaitCloseCode())
        }

    // === #495: the client-side deadline fixes (#472 / #477), mirrored on the server =================

    /** Encodes one QPACK encoder instruction to the bytes a client puts on its encoder stream. */
    private fun encoderBytes(instruction: QpackEncoderInstruction): List<Int> {
        val buf = FixtureBuffers.allocate(256.bytes)
        QpackEncoderInstructionCodec.encode(buf, instruction)
        buf.resetForRead()
        return (0 until buf.remaining()).map { buf.readByte().toInt() and 0xFF }
    }

    /** Encodes one QPACK decoder instruction to the bytes a client puts on its decoder stream. */
    private fun decoderBytes(instruction: QpackDecoderInstruction): List<Int> {
        val buf = FixtureBuffers.allocate(256.bytes)
        QpackDecoderInstructionCodec.encode(buf, instruction)
        buf.resetForRead()
        return (0 until buf.remaining()).map { buf.readByte().toInt() and 0xFF }
    }

    /** A client request stream carrying [headers] as its HEADERS frame, then FIN. */
    private fun clientRequest(
        id: Long,
        headers: Http3Frame.Headers,
    ): QuicIncomingStream = peerStream(id, RecordingByteStream(listOf(dataChunk(frameBytes(headers)), Outcome.failed(End.PeerFinished))))

    /** The pseudo-headers of a GET, in RFC 9114 §4.3.1 order. */
    private val getPseudoFields =
        listOf(
            QpackHeaderField(":method", "GET"),
            QpackHeaderField(":scheme", "https"),
            QpackHeaderField(":authority", "h.test"),
            QpackHeaderField(":path", "/"),
        )

    /**
     * **A client whose QPACK streams go quiet must not kill the server's pumps (#495, mirroring #472).**
     *
     * [Http3ServerConnection] read both client QPACK streams under `config.readPolicy.toDuration()` —
     * [TransportConfig]'s default `Deadline.Within(15.seconds)`. Those streams are idle *by design*: a
     * client inserts into the dynamic table only when it has a header worth reusing, and acknowledges only
     * what the server's encoder inserted. Silence there is ordinary, but the QUIC leaf raises
     * `TimeoutCancellationException` on it — a `CancellationException` — and `serve()`'s per-stream
     * `launch` child completing with one is *cancelled, not failed*: the pump vanished, nothing logged,
     * no abort, and the server's decoder table stopped following the client's encoder.
     *
     * Three witnesses, none of which reads the pump. The request the client sends AFTER the silence: its
     * HEADERS reference the entries the client inserted after the silence, so with the pump dead the
     * server's decoder parks on a Required Insert Count it will never reach and the handler never runs.
     * The Insert Count Increment the decoder emits on the server's own decoder stream when it applies an
     * insert (RFC 9204 §4.4.3). And each client QPACK stream being read through to its end-of-stream,
     * which lies on the far side of the silence. The client's control stream already read with no
     * deadline; only the two pumps armed one.
     */
    @Test
    fun aSilentClientQpackStreamPairStillDecodesTheNextRequest(): TestResult =
        recordedTest {
            // A client-side encoder produces the wire bytes: Set Capacity + insert instructions for the
            // server's decoder, and a request field section whose x-after-silence line (and :authority) is a
            // dynamic reference to those inserts — Required Insert Count > 0, so the decode depends on them.
            val clientInstructions = mutableListOf<QpackEncoderInstruction>()
            val clientEncoder = QpackEncoderDriver(peerMaxCapacity = 4096.bytes, peerMaxBlockedStreams = 100) { clientInstructions += it }
            clientEncoder.setCapacity(4096.bytes)
            val section =
                clientEncoder
                    .encodeSection(
                        getPseudoFields + QpackHeaderField("x-after-silence", "applied"),
                        Http3StreamId(0),
                        BufferPool(factory = FixtureBuffers),
                    ).payload
            val setCapacity = clientInstructions.first()
            val inserts = clientInstructions.drop(1)
            assertTrue(setCapacity is QpackEncoderInstruction.SetCapacity, "sanity: the encoder announces its capacity first")
            assertTrue(
                inserts.isNotEmpty(),
                "sanity: the section must reference dynamic-table inserts, or it cannot tell whether the pump applied them",
            )

            // Neither is ever FINed: a QPACK instruction stream that FINs is a connection error of its own
            // (RFC 9204 §4.2), and this test is about the pumps surviving silence, not about that.
            val clientQpackEncoder =
                SilentThenSpeakingStream(
                    first = listOf(Http3StreamType.QPACK_ENCODER.toInt()) + encoderBytes(setCapacity),
                    // Longer than the 15s default, so the deadline the pump armed expires inside the silence.
                    silence = 20.seconds,
                    afterSilence = inserts.flatMap { encoderBytes(it) },
                    stayOpenFor = 1.hours,
                    endsWith = StreamEnding.ConnectionGone(),
                )
            val clientQpackDecoder =
                SilentThenSpeakingStream(
                    first = listOf(Http3StreamType.QPACK_DECODER.toInt()),
                    silence = 20.seconds,
                    // The client abandoning a section's references (§4.4.2) — nothing for the server to act on
                    // (it has no encoder: the client advertised capacity 0), but the pump must still be reading.
                    afterSilence = decoderBytes(QpackDecoderInstruction.StreamCancellation(Http3StreamId(0))),
                    stayOpenFor = 1.hours,
                    endsWith = StreamEnding.ConnectionGone(),
                )
            val server = ServerStreams()
            val decodedHeaders = CompletableDeferred<List<QpackHeaderField>>()
            lateinit var scope: FakeQuicConnection
            // Not runServer: with the pumps dead the request's decode parks forever, and coroutineScope would
            // wait on it. A separate job lets advanceUntilIdle run the clock out and the assertions fail by name.
            val serverJob =
                launch {
                    coroutineScope {
                        scope =
                            FakeQuicConnection(
                                server.outgoing(),
                                flow {
                                    emit(openClientControl(frameBytes(clientSettings())))
                                    emit(peerStream(6, clientQpackEncoder))
                                    emit(peerStream(10, clientQpackDecoder))
                                    delay(25.seconds) // past the silence: the inserts have been on the wire for 5s
                                    emit(clientRequest(id = 0, headers = Http3Frame.Headers(section)))
                                },
                            )
                        serverOver(
                            this,
                            scope,
                            TransportConfig.Default.leaked(),
                            qpackCapacity = 4096,
                            onRequest = {
                                decodedHeaders.complete(
                                    request.head.fields
                                        .pairs()
                                        .map { QpackHeaderField(it.first, it.second) },
                                )
                                respond(h3Head(Status(200)))
                            },
                        ).serve()
                    }
                }
            try {
                testScheduler.advanceUntilIdle()

                assertTrue(
                    decodedHeaders.isCompleted,
                    "the client's QPACK encoder stream went quiet for 20s — longer than the default 15s read " +
                        "deadline — then inserted ${inserts.size} entries, and 5s after that a request arrived whose " +
                        "HEADERS reference them (Required Insert Count ${inserts.size}). The handler never ran: the " +
                        "server's decoder is parked waiting for inserts its pump will never apply, because the pump " +
                        "expired in the silence as a cancelled child (#495, #472's mechanism). " +
                        "encoderStreamReadToEnd=${clientQpackEncoder.readToEnd}, " +
                        "decoderStreamReadToEnd=${clientQpackDecoder.readToEnd}, " +
                        "serverDecoderStreamBytes=${server.qpackDecoder.written.size}, " +
                        "aborted=${scope.closeErrorCode.isCompleted}",
                )
                assertEquals(
                    "applied",
                    decodedHeaders.await().firstOrNull { it.name == "x-after-silence" }?.value,
                    "the dynamic-table reference must decode to the value the client inserted after the silence",
                )
                assertEquals(
                    listOf(Http3StreamType.QPACK_DECODER.toInt()),
                    server.qpackDecoder.written.take(1),
                    "sanity: the server's decoder stream starts with its type prefix",
                )
                assertTrue(
                    server.qpackDecoder.written.size > 1,
                    "applying the inserts must emit Insert Count Increments on the server's decoder stream " +
                        "(RFC 9204 §4.4.3), beyond its type prefix",
                )
                assertTrue(
                    clientQpackEncoder.readToEnd,
                    "the client's encoder stream must be read through to end-of-stream, past the silence",
                )
                assertTrue(
                    clientQpackDecoder.readToEnd,
                    "the client's decoder stream must be read through to end-of-stream, past the silence",
                )
                assertFalse(scope.closeErrorCode.isCompleted, "a quiet QPACK stream is not a connection error")
            } finally {
                serverJob.cancelAndJoin()
            }
        }

    /**
     * **The same stall one read later, with WebTransport off: a request stream that never sends HEADERS
     * (#495).** Without a mux there is no peek; the first read the deadline governs is `readRequestHeaders`'s
     * `nextFrame`, and its expiry took the same cancellation arm. The arm that names the stall wraps the
     * whole request, so every deadline-governed read on a request stream ends the same way: named, the
     * client told, the connection intact.
     */
    @Test
    fun aRequestStreamThatNeverSendsHeadersIsAbandonedByName(): TestResult {
        val stalled = StalledStream(prefix = emptyList())
        return runServer(listOf(clientControl(frameBytes(clientSettings())), peerStream(0, stalled))) { scope ->
            assertEquals(
                Disposition.Reset(Http3ErrorCode.REQUEST_CANCELLED),
                stalled.disposition,
                "client request stream 0 sent nothing for longer than the default 15s read deadline and no " +
                    "HEADERS ever came. It must be abandoned by name with H3_REQUEST_CANCELLED (RFC 9114 §4.1.1); " +
                    "untouched means readRequestHeaders's deadline died as a cancellation (#495). " +
                    "aborted=${scope.closeErrorCode.isCompleted}",
            )
            assertFalse(scope.closeErrorCode.isCompleted, "one stalled request stream must not become a connection error")
        }
    }

    /**
     * **A client unidirectional stream that never sends its type is abandoned by name (#495 — the
     * unidirectional shape #509 found).** `handleUniStream` read the type prefix (RFC 9114 §6.2) with no
     * deadline at all, so a client that opened a unidirectional stream and said nothing was waited on
     * forever — the one peer-initiated stream on the server that could still tie up a handler
     * indefinitely — and any bound put on that read would have died as a cancellation like the bidi peek.
     * The rule is the bidi one: a client that opens a stream and says nothing must not be waited on
     * forever, and giving up on it must have a name and reach the client.
     */
    @Test
    fun aUniStreamThatNeverSendsItsTypeIsAbandonedByName(): TestResult =
        recordedTest {
            val stalled = StalledStream(prefix = emptyList()) // opened, then silent: not even a type
            lateinit var scope: FakeQuicConnection
            // Not runServer: with the type read unbounded the handler parks forever and coroutineScope would
            // wait on it. A separate job lets the clock be run out past the deadline and the assertion fail by name.
            val serverJob =
                launch {
                    coroutineScope {
                        scope =
                            FakeQuicConnection(
                                serverOutgoing(),
                                listOf(clientControl(frameBytes(clientSettings())), peerStream(6, stalled)).asFlow(),
                            )
                        serverOver(
                            this,
                            scope,
                            TransportConfig.Default.leaked(),
                            qpackCapacity = 0,
                            onRequest = { respond(h3Head(Status(200))) },
                        ).serve()
                    }
                }
            try {
                testScheduler.advanceTimeBy(29.seconds)
                testScheduler.runCurrent()
                assertEquals(Disposition.Open, stalled.disposition, "inside the 30 s head wait")
                testScheduler.advanceTimeBy(2.seconds) // past the 30 s head wait
                testScheduler.runCurrent()

                assertEquals(
                    Disposition.Reset(Http3ErrorCode.REQUEST_CANCELLED),
                    stalled.disposition,
                    "client uni stream 6 sent nothing — not even its type — for 31s, past the default 30s head " +
                        "wait. It must be abandoned by name with H3_REQUEST_CANCELLED (RFC 9114 §4.1.1); Open " +
                        "means the server is still waiting on it, or gave up on it silently (#495). " +
                        "aborted=${scope.closeErrorCode.isCompleted}",
                )
                assertFalse(scope.closeErrorCode.isCompleted, "one stalled uni stream must not become a connection error")
            } finally {
                serverJob.cancelAndJoin()
            }
        }

    /**
     * The gap a request body may have is the server's own `contentWait`, not the transport's read policy (which has no limit by
     * default): a client that sent its head and then nothing ends the handler's body read once the wait has passed, and not before.
     */
    @Test
    fun aRequestBodyThatStallsEndsAtTheServersContentWait(): TestResult =
        recordedTest {
            val stalled = StalledStream(prefix = frameBytes(requestHeadersFrame())) // the head, then silence
            val ended = CompletableDeferred<Boolean>()
            var bodyEnd: Throwable? = null
            val serverJob =
                launch {
                    coroutineScope {
                        val scope =
                            FakeQuicConnection(
                                serverOutgoing(),
                                listOf(clientControl(frameBytes(clientSettings())), peerStream(0, stalled)).asFlow(),
                            )
                        serverOver(
                            this,
                            scope,
                            TransportConfig.Default.leaked(),
                            qpackCapacity = 0,
                            onRequest = {
                                val ok =
                                    try {
                                        request.body.retainAll(64.MiB).fold({
                                            it.use { held -> held.contiguous() }
                                            true
                                        }, { false })
                                    } catch (e: kotlinx.coroutines.CancellationException) {
                                        throw e
                                    } catch (e: Throwable) {
                                        bodyEnd = e
                                        false
                                    }
                                ended.complete(!ok)
                                respond(h3Head(Status.Ok))
                            },
                            options = Http3Told(waits = ServerWaits.Default.withContent(5.seconds)),
                        ).serve()
                    }
                }
            try {
                testScheduler.advanceTimeBy(4.seconds)
                testScheduler.runCurrent()
                assertFalse(ended.isCompleted, "inside the 5 s content wait the body read is still waiting")
                testScheduler.advanceTimeBy(2.seconds)
                testScheduler.runCurrent()
                assertTrue(
                    ended.isCompleted && ended.await(),
                    "the body read ends with a failure once the content wait has passed (ended: $bodyEnd)",
                )
            } finally {
                serverJob.cancelAndJoin()
            }
        }

    /**
     * The control for the two above: a **genuinely** cancelled server leaves a stalled stream untouched and
     * unnamed — the connection's teardown reclaims it. That is what makes the reset the deadline's alone: a
     * fix that caught `CancellationException` wholesale (the ordering trap #472 documents, from the other
     * side) would report cancellation as a deadline and fail here.
     */
    @Test
    fun aCancelledServerLeavesAStalledStreamUnnamed(): TestResult =
        recordedTest {
            val stalled = StalledStream(prefix = emptyList())
            val serverJob =
                launch {
                    coroutineScope {
                        val scope = FakeQuicConnection(serverOutgoing(), listOf(peerStream(0, stalled)).asFlow())
                        serverOver(
                            this,
                            scope,
                            TransportConfig.Default.leaked(),
                            qpackCapacity = 0,
                            onRequest = { respond(h3Head(Status(200))) },
                        ).serve()
                        // coroutineScope now waits on the request handler, parked on the stalled peek.
                    }
                }
            testScheduler.advanceTimeBy(1.seconds) // the peek is parked on the stall, well inside its 15s deadline
            assertEquals(Disposition.Open, stalled.disposition, "sanity: nothing has happened to the stream yet")

            serverJob.cancelAndJoin()

            assertEquals(
                Disposition.Open,
                stalled.disposition,
                "a cancelled server must leave the stalled stream untouched: cancellation is not a deadline, " +
                    "and resetting it with H3_REQUEST_CANCELLED would be the #477 confusion in reverse",
            )
        }

    /**
     * The harder control: a **parent** `withTimeout` cancels every child *with its own*
     * `TimeoutCancellationException`, so inside the handler the exception that surfaces from the parked
     * read is indistinguishable **by type** from a read deadline. Only the job tells them apart — a read
     * deadline leaves the child active, a cancellation does not — and a fix keyed on the type alone would
     * reset this stream and report a teardown as a stall.
     */
    @Test
    fun aParentDeadlineCancellingTheServerIsNotAStreamDeadline(): TestResult =
        recordedTest {
            val stalled = StalledStream(prefix = emptyList())
            try {
                withTimeout(1.seconds) {
                    val scope = FakeQuicConnection(serverOutgoing(), listOf(peerStream(0, stalled)).asFlow())
                    serverOver(
                        this,
                        scope,
                        TransportConfig.Default.leaked(),
                        qpackCapacity = 0,
                        onRequest = { respond(h3Head(Status(200))) },
                    ).serve()
                    // withTimeout's scope waits on its children: the handler, parked on the stalled peek.
                }
                fail("withTimeout(1s) around a server parked on a stalled client stream must expire, not return")
            } catch (e: TimeoutCancellationException) {
                // The parent's deadline — the one that is supposed to fire here.
            }

            assertEquals(
                Disposition.Open,
                stalled.disposition,
                "the server was cancelled by a parent withTimeout(1s), well inside the stream's own 15s read " +
                    "deadline, and its handler received that parent's TimeoutCancellationException. A reset with " +
                    "H3_REQUEST_CANCELLED here means the fix keyed on the exception's type and reported a " +
                    "cancellation as a stream stall — the #477 confusion in reverse",
            )
        }

    /**
     * The same control for the QPACK pumps' arm (#495, item 3 mirrored): the arm that names a pump's
     * deadline as [Http3Violation.QpackPumpDeadlineExpired] and aborts the connection must not fire when
     * the `TimeoutCancellationException` is a parent's. A pump reads with no deadline of its own, so one
     * arriving while the pump is still active can only be a read deadline; one arriving cancelled is
     * somebody else's, and aborting on it sends QPACK_ENCODER_STREAM_ERROR to a client that did nothing wrong.
     */
    @Test
    fun aParentDeadlineCancellingTheServerIsNotAQpackPumpDeadline(): TestResult =
        recordedTest {
            // The client's encoder stream: its type byte, then silence — the pump parks on an unbounded read.
            val clientQpackEncoder = StalledStream(prefix = listOf(Http3StreamType.QPACK_ENCODER.toInt()))
            lateinit var scope: FakeQuicConnection
            try {
                withTimeout(1.seconds) {
                    scope = FakeQuicConnection(serverOutgoing(), listOf(peerStream(6, clientQpackEncoder)).asFlow())
                    serverOver(
                        this,
                        scope,
                        TransportConfig.Default.leaked(),
                        qpackCapacity = 4096,
                        onRequest = { respond(h3Head(Status(200))) },
                    ).serve()
                    // withTimeout's scope waits on its children: the pump, parked on the stalled stream.
                }
                fail("withTimeout(1s) around a server parked in a QPACK pump must expire, not return")
            } catch (e: TimeoutCancellationException) {
                // The parent's deadline — the one that is supposed to fire here.
            }

            assertFalse(
                scope.closeErrorCode.isCompleted,
                "the server was cancelled by a parent withTimeout(1s) while its pump for the client's QPACK " +
                    "encoder stream was parked on a read with no deadline of its own. The pump received that " +
                    "parent's TimeoutCancellationException; an abort here means the pump's arm keyed on the " +
                    "exception's type alone and reported a teardown as its own deadline (#495)",
            )
        }

    // === #512: a bad client QPACK instruction is a CONNECTION error (RFC 9204 §4.2) ================

    /** A client QPACK [type] instruction stream: its type prefix, then [instruction] bytes, then FIN. */
    private fun clientQpackStream(
        id: Long,
        type: Long,
        instruction: List<Int>,
    ): QuicIncomingStream =
        peerStream(
            id,
            RecordingByteStream(listOf(dataChunk(listOf(type.toInt()) + instruction), Outcome.failed(End.PeerFinished))),
        )

    /** An Insert with Name Reference naming static index 9999 — the static table has 99 entries. */
    private fun badEncoderInstruction(): List<Int> =
        encoderBytes(QpackEncoderInstruction.InsertWithNameRef(nameIndex = 9999, isStatic = true, value = "x"))

    /**
     * **A bad instruction on the client's QPACK encoder stream ends the connection, not just that stream
     * (#512).**
     *
     * RFC 9204 §4.2: an endpoint that detects an error on the peer's QPACK instruction stream MUST treat
     * it as a *connection* error of type `QPACK_ENCODER_STREAM_ERROR` / `QPACK_DECODER_STREAM_ERROR`
     * (§8.3). Nothing local recovers from one: that stream is the only thing keeping this decoder's
     * dynamic table equal to the client's encoder table, so once an instruction is refused the two have
     * diverged and every later field section referencing the table decodes to the wrong fields or blocks
     * on a Required Insert Count that never arrives (#472's symptom by another route).
     *
     * The server raised exactly that typed violation and then swallowed it: the pump threw
     * [Http3StreamException], nothing caught it before [Http3ServerConnection.serve]'s per-stream `catch`,
     * and that arm exists to keep *one request* from taking the connection down. The client has had the
     * escalating arm since #472 — this is the server growing its half.
     */
    @Test
    fun aBadClientEncoderInstructionAbortsTheConnection(): TestResult =
        runServer(
            listOf(
                clientControl(frameBytes(clientSettings())),
                clientQpackStream(id = 6, type = Http3StreamType.QPACK_ENCODER, instruction = badEncoderInstruction()),
            ),
            qpackCapacity = 4096,
        ) { scope ->
            assertTrue(
                scope.closeErrorCode.isCompleted,
                "the client's QPACK encoder stream carried an instruction naming static index 9999, which does " +
                    "not exist. RFC 9204 §4.2 makes that a connection error of type QPACK_ENCODER_STREAM_ERROR: " +
                    "this decoder's dynamic table can no longer be equal to the client's encoder table, so every " +
                    "later dynamic field section is wrong or blocked. The connection is still open, so the typed " +
                    "violation reached serve()'s per-stream catch and was swallowed as one stream's failure (#512)",
            )
            assertEquals(
                Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR,
                scope.awaitCloseCode(),
                "the CONNECTION_CLOSE must carry the encoder stream's own code (RFC 9204 §8.3), not a generic one",
            )
        }

    /**
     * **The same for the client's QPACK decoder stream (#512).** §4.2 names both instruction streams and
     * §8.3 gives the decoder stream its own code. The witness instruction is a Section Acknowledgment for
     * a stream with no outstanding section ([Http3Violation.Qpack.QpackSectionAckWithoutOutstanding]) — this
     * encoder cannot release references it never took, so the two tables have diverged exactly as above.
     *
     * The server only has an encoder to desync when the client advertised a non-zero
     * `QPACK_MAX_TABLE_CAPACITY`, so this client's SETTINGS do — and the instruction is delivered a second
     * later, so those SETTINGS have provably been applied before it arrives.
     */
    @Test
    fun aBadClientDecoderInstructionAbortsTheConnection(): TestResult =
        runServer(
            flow {
                // Conformant, so the connection's only error can be the one under test (#530).
                emit(openClientControl(frameBytes(settings(Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 4096L)))))
                delay(1.seconds) // the SETTINGS have been read, so the server's encoder exists
                emit(
                    clientQpackStream(
                        id = 10,
                        type = Http3StreamType.QPACK_DECODER,
                        instruction = decoderBytes(QpackDecoderInstruction.SectionAck(Http3StreamId(0))),
                    ),
                )
            },
            qpackCapacity = 4096,
        ) { scope ->
            assertTrue(
                scope.closeErrorCode.isCompleted,
                "the client's QPACK decoder stream acknowledged a field section on stream 0 that this server " +
                    "never sent. RFC 9204 §4.2 makes that a connection error of type QPACK_DECODER_STREAM_ERROR; " +
                    "the connection is still open, so the typed violation was swallowed per-stream (#512)",
            )
            assertEquals(
                Http3ErrorCode.QPACK_DECODER_STREAM_ERROR,
                scope.awaitCloseCode(),
                "the CONNECTION_CLOSE must carry the decoder stream's own code (RFC 9204 §8.3)",
            )
        }

    /**
     * **A request arriving after a QPACK abort is failed with the typed reason, not parked forever
     * (#512).**
     *
     * This is what the escalation is *for*. The client's encoder stream carried one bad instruction, so
     * this decoder's table stopped tracking the client's — and the request that follows encodes its
     * `:authority` and `x-dynamic` lines as dynamic references, i.e. with a Required Insert Count above
     * what the table holds. [QpackDecoderDriver.decodeSection] blocks on exactly that count (RFC 9204 §2.2.1)
     * and nothing will ever raise it: the handler never runs and the client's stream is never answered.
     *
     * So an aborted connection must stop serving. The witness is the client's view of the request stream —
     * reset carrying the connection's own error code — where a server that kept going leaves it
     * [Disposition.Open] with a coroutine parked on it for the life of the connection.
     */
    @Test
    fun aRequestArrivingAfterAQpackAbortIsFailedNotParked(): TestResult =
        recordedTest {
            // A client-side encoder produces a field section whose Required Insert Count is above zero: it
            // references dynamic entries, so decoding it needs inserts the aborted pump can never apply.
            val clientInstructions = mutableListOf<QpackEncoderInstruction>()
            val clientEncoder = QpackEncoderDriver(peerMaxCapacity = 4096.bytes, peerMaxBlockedStreams = 100) { clientInstructions += it }
            clientEncoder.setCapacity(4096.bytes)
            val section =
                clientEncoder
                    .encodeSection(
                        getPseudoFields + QpackHeaderField("x-dynamic", "referenced"),
                        Http3StreamId(0),
                        BufferPool(factory = FixtureBuffers),
                    ).payload
            assertTrue(
                clientInstructions.drop(1).isNotEmpty(),
                "sanity: the section must reference dynamic-table inserts, or its decode would not block",
            )
            val request = StalledStream(prefix = frameBytes(Http3Frame.Headers(section)))
            lateinit var scope: FakeQuicConnection
            // Not runServer: an unserved request parks its handler forever and coroutineScope would wait on
            // it. A separate job lets the clock run out and the assertion fail by name instead of hanging.
            val serverJob =
                launch {
                    coroutineScope {
                        scope =
                            FakeQuicConnection(
                                serverOutgoing(),
                                flow {
                                    // Conformant, so the abort under test is the only one (#530).
                                    emit(openClientControl(frameBytes(clientSettings())))
                                    emit(
                                        clientQpackStream(
                                            id = 6,
                                            type = Http3StreamType.QPACK_ENCODER,
                                            instruction = badEncoderInstruction(),
                                        ),
                                    )
                                    delay(1.seconds) // the bad instruction has been read: the connection is aborted
                                    emit(peerStream(0, request))
                                },
                            )
                        serverOver(
                            this,
                            scope,
                            TransportConfig.Default.leaked(),
                            qpackCapacity = 4096,
                            onRequest = { respond(h3Head(Status(200))) },
                        ).serve()
                    }
                }
            try {
                testScheduler.advanceTimeBy(60.seconds) // four times the 15s read deadline
                testScheduler.runCurrent()

                assertEquals(
                    Disposition.Reset(Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR),
                    request.disposition,
                    "the connection was aborted with QPACK_ENCODER_STREAM_ERROR before this request arrived, and " +
                        "its HEADERS reference dynamic entries the aborted pump can never insert. Open means the " +
                        "server took the request anyway and parked in decodeSection waiting for a Required Insert " +
                        "Count that will never arrive — the client left with no response and no error (#512). " +
                        "aborted=${scope.closeErrorCode.isCompleted}",
                )
            } finally {
                serverJob.cancelAndJoin()
            }
        }

    // === #513: an idle-by-design critical stream is not read under the request deadline ============

    /**
     * **A static-only server still reads the client's QPACK streams after they have been quiet past the
     * read deadline (#513).**
     *
     * With `qpackCapacity = 0` this server has no dynamic table, so it does not decode the client's QPACK
     * instruction streams — but RFC 9204 §4.2 has a conformant client open both whatever capacity anyone
     * advertised, and something must keep reading them or the client's flow-control window for each fills
     * and stays full. That is what [Http3ServerConnection.drain] is for, and it read under
     * `config.readPolicy.toDuration()` — [TransportConfig]'s default `Deadline.Within(15.seconds)`.
     *
     * A client advertising `QPACK_MAX_TABLE_CAPACITY: 0` sends no instruction at all, so those streams are
     * silent by design; at 15s the drain's read raised `TimeoutCancellationException`, which — being a
     * `CancellationException` — completed `serve()`'s `launch` child as *cancelled rather than failed*. The
     * drain vanished with nothing logged and the stream it was keeping open was never read again. Idle is
     * not failure here, exactly as for the pumps #472/#495 fixed; liveness is the connection's idle timeout.
     *
     * [SilentThenSpeakingStream.readToEnd] is the witness: it turns true only on the read *after* the
     * silence, which a drain that expired inside the silence never reaches.
     */
    @Test
    fun idleDrainedClientQpackStreamsAreStillReadAfterTheDeadline(): TestResult {
        val clientQpackEncoder =
            SilentThenSpeakingStream(
                first = listOf(Http3StreamType.QPACK_ENCODER.toInt()),
                // Longer than the 15s default, so a deadline armed on the drain expires inside the silence.
                silence = 20.seconds,
                afterSilence = encoderBytes(QpackEncoderInstruction.SetCapacity(0)),
                endsWith = StreamEnding.ConnectionGone(),
            )
        val clientQpackDecoder =
            SilentThenSpeakingStream(
                first = listOf(Http3StreamType.QPACK_DECODER.toInt()),
                silence = 20.seconds,
                afterSilence = decoderBytes(QpackDecoderInstruction.StreamCancellation(Http3StreamId(0))),
                endsWith = StreamEnding.ConnectionGone(),
            )
        return runServer(
            listOf(
                clientControl(frameBytes(clientSettings())),
                peerStream(6, clientQpackEncoder),
                peerStream(10, clientQpackDecoder),
            ),
            qpackCapacity = 0,
        ) { scope ->
            assertTrue(
                clientQpackEncoder.readToEnd,
                "the client opened its QPACK encoder stream and — advertising QPACK_MAX_TABLE_CAPACITY: 0, as " +
                    "RFC 9204 §4.2 permits — said nothing on it for 20s, longer than the default 15s read " +
                    "deadline, then spoke. The drain that keeps its flow-control window open must still have " +
                    "been reading: false means it expired in the silence and died as a cancelled child (#513), " +
                    "and the client's window for the stream fills and stays full. " +
                    "aborted=${scope.closeErrorCode.isCompleted}",
            )
            assertTrue(
                clientQpackDecoder.readToEnd,
                "the same for the client's QPACK decoder stream, which §4.2 has it open whatever capacity " +
                    "either side advertised",
            )
            assertFalse(scope.closeErrorCode.isCompleted, "a quiet QPACK stream is not a connection error")
        }
    }

    // === #530: a client that closes a critical stream ends the connection ==========================

    /**
     * Client streams delivered on a connection that stays **live** for [liveFor] afterwards.
     * [FakeQuicConnection.acceptEachStream] returns when its streams run out, so a plain list is a connection that ends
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
     * **A client that FINs its control stream ends the connection with H3_CLOSED_CRITICAL_STREAM
     * (#530).**
     *
     * RFC 9114 §6.2.1: "The sender MUST NOT close the control stream, and the receiver MUST NOT request
     * that the sender close the control stream. If either control stream is closed at any point, this
     * MUST be treated as a connection error of type H3_CLOSED_CRITICAL_STREAM." *Either* — the rule is
     * one rule for both endpoints, and this is the server's half of the client case in
     * [Http3ConnectionTests].
     *
     * The client control stream here is well-formed (type prefix `0x00`, SETTINGS first) and then FINs
     * while the connection is live. `readControlFrames` `break`ed on that end-of-stream and
     * [Http3ServerConnection.handleControl] returned: the stream carrying MAX_PUSH_ID, GOAWAY and
     * CANCEL_PUSH was gone and the server went on serving as though nothing had happened.
     */
    @Test
    fun aClientThatClosesItsControlStreamAbortsTheConnection(): TestResult {
        val laterRequest = StalledStream(prefix = frameBytes(requestHeadersFrame()))
        return runServer(
            flow {
                emit(clientControl(frameBytes(clientSettings()), endsWith = StreamEnding.PeerFin))
                delay(1.seconds) // the control stream's FIN has been observed, on a live connection
                emit(peerStream(0, laterRequest))
            },
        ) { scope ->
            assertTrue(
                scope.closeErrorCode.isCompleted,
                "the client sent valid SETTINGS on its control stream and then FINed it while the connection was " +
                    "live. RFC 9114 §6.2.1 makes that a connection error of type H3_CLOSED_CRITICAL_STREAM; the " +
                    "connection is still open, so the control handler simply returned on end-of-stream and the " +
                    "server kept serving a connection whose control stream no longer exists (#530)",
            )
            assertEquals(
                Http3ErrorCode.CLOSED_CRITICAL_STREAM,
                scope.awaitCloseCode(),
                "the CONNECTION_CLOSE must carry H3_CLOSED_CRITICAL_STREAM (RFC 9114 §8.1)",
            )
            assertEquals(
                Disposition.Reset(Http3ErrorCode.CLOSED_CRITICAL_STREAM),
                laterRequest.disposition,
                "and a request arriving after the abort is answered with the connection's own code rather than " +
                    "parked (the #512 arm), so the client learns why it will get no response",
            )
        }
    }

    /**
     * **A client that FINs its QPACK encoder stream ends the connection (#530).** RFC 9204 §4.2: "The
     * sender MUST NOT close either of these streams, and the receiver MUST NOT request that the sender
     * close either of these streams. Closure of either unidirectional stream type MUST be treated as a
     * connection error of type H3_CLOSED_CRITICAL_STREAM."
     *
     * With `qpackCapacity = 4096` this server reads the stream through
     * [Http3ServerConnection.readClientEncoderInstructions], whose `reader.next() ?: break` made the FIN
     * indistinguishable from a healthy exit: the pump returned and this decoder's dynamic table stopped
     * tracking the client's encoder table with nothing recorded anywhere.
     */
    @Test
    fun aClientThatClosesItsQpackEncoderStreamAbortsTheConnection(): TestResult =
        runServer(
            liveStreams(
                clientQpackStream(
                    id = 6,
                    type = Http3StreamType.QPACK_ENCODER,
                    instruction = encoderBytes(QpackEncoderInstruction.SetCapacity(0)),
                ),
            ),
            qpackCapacity = 4096,
        ) { scope ->
            assertTrue(
                scope.closeErrorCode.isCompleted,
                "the client sent a valid instruction on its QPACK encoder stream and FINed it while the " +
                    "connection was live — RFC 9204 §4.2 makes that a connection error of type " +
                    "H3_CLOSED_CRITICAL_STREAM. The connection is still open, so the pump treated the FIN as a " +
                    "healthy exit and this decoder's table silently stopped tracking the client's (#530)",
            )
            assertEquals(Http3ErrorCode.CLOSED_CRITICAL_STREAM, scope.awaitCloseCode())
        }

    /** **The same for the client's QPACK decoder stream (#530)** — §4.2 names both instruction streams. */
    @Test
    fun aClientThatClosesItsQpackDecoderStreamAbortsTheConnection(): TestResult =
        runServer(
            liveStreams(
                clientQpackStream(
                    id = 10,
                    type = Http3StreamType.QPACK_DECODER,
                    instruction = decoderBytes(QpackDecoderInstruction.StreamCancellation(Http3StreamId(0))),
                ),
            ),
            qpackCapacity = 4096,
        ) { scope ->
            assertTrue(
                scope.closeErrorCode.isCompleted,
                "the client FINed its QPACK decoder stream while the connection was live — RFC 9204 §4.2 makes " +
                    "that a connection error of type H3_CLOSED_CRITICAL_STREAM. The connection is still open, so " +
                    "the pump returned on end-of-stream and said nothing (#530)",
            )
            assertEquals(Http3ErrorCode.CLOSED_CRITICAL_STREAM, scope.awaitCloseCode())
        }

    /**
     * **A static-only server escalates the same closure, which reaches it through `drain` (#530).**
     *
     * With `qpackCapacity = 0` there is no dynamic table, so nothing interprets the client's QPACK
     * instruction streams — but RFC 9204 §4.2 still has a conformant client open both ("An endpoint MUST
     * allow its peer to create an encoder stream and a decoder stream even if the connection's settings
     * prevent their use"), and closing one is still the connection error. Those streams land in
     * [Http3ServerConnection.drain], which returned on end-of-stream exactly as it does for a GREASE
     * stream. That is why the escalation has to live where the FIN is *observed* rather than only in the
     * pumps: on this configuration the pumps never run at all.
     */
    @Test
    fun aStaticOnlyServerAbortsWhenTheClientClosesADrainedQpackStream(): TestResult =
        runServer(
            liveStreams(clientUniStream(id = 6, type = Http3StreamType.QPACK_ENCODER, endsWith = StreamEnding.PeerFin)),
            qpackCapacity = 0,
        ) { scope ->
            assertTrue(
                scope.closeErrorCode.isCompleted,
                "a QPACK encoder stream is critical whether or not this server has a dynamic table to apply it " +
                    "to (RFC 9204 §4.2). On a static-only server it is drained, and the connection is still open " +
                    "— so the drain returned on the client's FIN with nothing said (#530)",
            )
            assertEquals(Http3ErrorCode.CLOSED_CRITICAL_STREAM, scope.awaitCloseCode())
        }

    /**
     * **The connection ending under the critical-stream readers is not a closed critical stream.**
     *
     * A read on a stream the client never finished throws the connection's close when the connection goes
     * away — ours or the client's — and only the client's FIN reads as end-of-stream. Here the control
     * stream and both drained QPACK streams end with that close *before* the client-stream flow
     * completes, the ordering a local close produces when the readers wake ahead of the router. The
     * server must abort nothing.
     */
    @Test
    fun theConnectionEndingUnderTheCriticalStreamsIsNotAViolation(): TestResult {
        val closedLocally = StreamEnding.ConnectionGone(QuicConnectionEnd.Closed.ByUs.App(QuicError.NoError))

        fun critical(
            id: Long,
            prefix: List<Int>,
        ) = peerStream(id, OpenCriticalStream(prefix, openFor = 100.milliseconds, endsWith = closedLocally))
        return runServer(
            liveStreams(
                critical(2, listOf(Http3StreamType.CONTROL.toInt()) + frameBytes(clientSettings())),
                critical(6, listOf(Http3StreamType.QPACK_ENCODER.toInt())),
                critical(10, listOf(Http3StreamType.QPACK_DECODER.toInt())),
                // The flow completes well after every read has ended.
                liveFor = 1.seconds,
            ),
            qpackCapacity = 0,
        ) { scope ->
            assertFalse(
                scope.closeErrorCode.isCompleted,
                "the control and QPACK stream reads ended with the connection's close while the client-stream flow " +
                    "was still running. That is the connection going away, not the client closing a critical " +
                    "stream — sending H3_CLOSED_CRITICAL_STREAM here blames the client for our own close",
            )
        }
    }

    /**
     * **The client's FIN on its control stream is a violation whenever it is read.**
     *
     * End-of-stream is the client's FIN and nothing else, so what it means cannot depend on whether the
     * client-stream flow happened to complete before the reader got to it. Here the flow completes at once
     * and the FIN is read a second later: the order is explicit, not left to the dispatcher.
     */
    @Test
    fun aControlStreamFinReadAfterTheClientStreamFlowCompletedIsStillAViolation(): TestResult =
        runServer(
            listOf(
                peerStream(
                    2,
                    OpenCriticalStream(
                        listOf(Http3StreamType.CONTROL.toInt()) + frameBytes(clientSettings()),
                        openFor = 1.seconds,
                        endsWith = StreamEnding.PeerFin,
                    ),
                ),
            ),
        ) { scope ->
            assertTrue(
                scope.closeErrorCode.isCompleted,
                "the client FINed its control stream; the read returned end-of-stream, which is the client's FIN " +
                    "and nothing else. Whether the client-stream flow completed before the reader got there must " +
                    "not decide whether that is reported — no close means a timing flag, not the read, chose the " +
                    "verdict",
            )
            assertEquals(Http3ErrorCode.CLOSED_CRITICAL_STREAM, scope.awaitCloseCode())
        }

    // === Priority (RFC 9218) ================================================

    private fun requestWith(extra: List<QpackHeaderField>): FakeStream {
        val fields =
            listOf(
                QpackHeaderField(":method", "GET"),
                QpackHeaderField(":scheme", "https"),
                QpackHeaderField(":authority", "h.test"),
                QpackHeaderField(":path", "/"),
            ) + extra
        val head = Http3Frame.Headers(encodedFieldSection(fields))
        return peerStream(0, RecordingByteStream(listOf(dataChunk(frameBytes(head)), Outcome.failed(End.PeerFinished)))) as FakeStream
    }

    private fun FakeStream.scheduled(): List<StreamPriority> = send.priorities

    private fun priorityOf(
        level: Int,
        interleaving: Interleaving,
    ): StreamPriority =
        StreamPriority.Default
            .withUrgency((Urgency.of(level) as Urgency.Made.Ok).urgency)
            .withInterleaving(interleaving)

    private fun updateBytes(
        id: Long,
        value: String,
    ): List<Int> = frameBytes(Http3Frame.PriorityUpdateRequest(id, asciiBuffer(value)))

    @Test
    fun priority_theRequestsHeaderSchedulesItsResponse(): TestResult {
        val request = requestWith(listOf(QpackHeaderField("priority", "u=1, i")))
        return runServer(listOf(openClientControl(frameBytes(clientSettings())), request)) { scope ->
            assertFalse(scope.closeErrorCode.isCompleted)
            assertEquals(listOf(priorityOf(1, Interleaving.Incremental)), request.scheduled())
        }
    }

    @Test
    fun priority_aRequestWithNoHeaderIsScheduledAsTheRfcDefault(): TestResult {
        // quiche's own default is incremental urgency 127: the server states the RFC's, so a response never rides it by accident.
        val request = requestWith(emptyList())
        return runServer(listOf(openClientControl(frameBytes(clientSettings())), request)) {
            assertEquals(listOf(StreamPriority.Default), request.scheduled())
        }
    }

    @Test
    fun priority_aMalformedHeaderIsTheDefaultNotAnError(): TestResult {
        val request = requestWith(listOf(QpackHeaderField("priority", "u=,")))
        return runServer(listOf(openClientControl(frameBytes(clientSettings())), request)) { scope ->
            assertFalse(scope.closeErrorCode.isCompleted)
            assertEquals(listOf(StreamPriority.Default), request.scheduled())
        }
    }

    @Test
    fun priority_anUpdateThatArrivedBeforeTheRequestReplacesItsHeader(): TestResult {
        val request = requestWith(listOf(QpackHeaderField("priority", "u=5")))
        val control = openClientControl(frameBytes(clientSettings()) + updateBytes(0, "u=0, i"))
        val incoming =
            flow {
                emit(control)
                delay(100.milliseconds) // the PRIORITY_UPDATE is read before the request stream arrives
                emit(request)
            }
        return runServer(incoming) { scope ->
            assertFalse(scope.closeErrorCode.isCompleted)
            assertEquals(listOf(priorityOf(0, Interleaving.Incremental)), request.scheduled())
        }
    }

    @Test
    fun priority_anUpdateForARunningRequestReschedulesItAndTheHeaderDoesNotUndoIt(): TestResult =
        recordedTest {
            val request = requestWith(listOf(QpackHeaderField("priority", "u=5")))
            val gate = CompletableDeferred<Unit>()
            val control = openClientControl(frameBytes(clientSettings()) + updateBytes(0, "u=2"))
            val incoming =
                flow {
                    emit(request)
                    delay(100.milliseconds) // the request is running, held at the gate, when the update is read
                    emit(control)
                    delay(100.milliseconds)
                    gate.complete(Unit)
                }
            lateinit var scope: FakeQuicConnection
            coroutineScope {
                scope = FakeQuicConnection(serverOutgoing(), incoming)
                serverOver(this, scope, TransportConfig.Default.leaked(), 0L) {
                    gate.await()
                    respond(h3Head(Status.Ok))
                }.serve()
            }
            assertEquals(listOf(priorityOf(5, Interleaving.WholeFirst), priorityOf(2, Interleaving.WholeFirst)), request.scheduled())
        }

    @Test
    fun priority_aMalformedUpdateIsIgnored(): TestResult {
        val request = requestWith(listOf(QpackHeaderField("priority", "u=4")))
        val control = openClientControl(frameBytes(clientSettings()) + updateBytes(0, "u=oops,,"))
        val incoming =
            flow {
                emit(control)
                delay(100.milliseconds)
                emit(request)
            }
        return runServer(incoming) { scope ->
            assertFalse(scope.closeErrorCode.isCompleted)
            assertEquals(listOf(priorityOf(4, Interleaving.WholeFirst)), request.scheduled())
        }
    }

    @Test
    fun priority_anUpdateForAStreamThatIsNoRequestIsAnIdError(): TestResult =
        runServer(listOf(clientControl(frameBytes(clientSettings()) + updateBytes(1, "u=1")))) { scope ->
            assertEquals(Http3ErrorCode.ID_ERROR, scope.awaitCloseCode())
        }

    @Test
    fun priority_anUpdateForAPushTheServerNeverMadeIsAnIdError(): TestResult =
        runServer(
            listOf(clientControl(frameBytes(clientSettings()) + frameBytes(Http3Frame.PriorityUpdatePush(3, asciiBuffer("u=1"))))),
        ) { scope ->
            assertEquals(Http3ErrorCode.ID_ERROR, scope.awaitCloseCode())
        }

    @Test
    fun priority_anUpdateOnARequestStreamIsFrameUnexpected(): TestResult =
        runServer(
            listOf(
                openClientControl(frameBytes(clientSettings())),
                clientRequest(frameBytes(Http3Frame.PriorityUpdateRequest(0, asciiBuffer("u=1")))),
            ),
        ) { scope ->
            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, scope.awaitCloseCode())
        }
}
