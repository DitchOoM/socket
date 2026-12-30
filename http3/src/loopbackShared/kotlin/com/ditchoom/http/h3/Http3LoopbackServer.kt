package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.utf8Size
import com.ditchoom.buffer.writeText
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Settings
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.coroutines.EmptyCoroutineContext

/**
 * A minimal in-process HTTP/3 **server** responder, hand-rolled from the same RFC 9114 codecs the
 * [Http3Connection] client uses. The deterministic counterpart to the client for the loopback test
 * (see [Http3LoopbackTestSuite]) and the seed of a real HTTP/3 server role.
 *
 * Per accepted QUIC connection, [serve]:
 *  1. opens the server control unidirectional stream and writes the `0x00` type prefix + a SETTINGS
 *     frame (static-table-only QPACK: capacity 0, blocked-streams 0), mirroring
 *     [Http3Connection]'s bootstrap so the client's [Http3Connection.peerSettings] resolves;
 *  2. collects every peer-initiated stream — reading each client unidirectional stream's type
 *     prefix (RFC 9114 §6.2), accepting-and-ignoring the client control stream's SETTINGS, and
 *     draining QPACK/other uni streams so flow control keeps flowing; and handling each
 *     client-initiated **bidirectional** stream as one request;
 *  3. for a request stream, reads the HEADERS frame (and any DATA frames) via [Http3StreamReader] +
 *     [QpackFieldSectionCodec], invokes [respond], then writes the response HEADERS (+ optional DATA)
 *     frame(s) and FINs the send side ([H3Stream.finish]).
 *
 * With [qpackCapacity] > 0 the server also speaks **dynamic QPACK** (RFC 9204): it advertises the
 * capacity, decodes requests through a [QpackDecoderDriver] fed by the client's encoder stream, and
 * compresses responses through a [QpackEncoderDriver] (sized to the client's advertised table) — so the
 * loopback exercises dynamic QPACK in both directions. With capacity 0 (default) it stays static-only.
 *
 * Intentionally minimal otherwise: no server push (this library has none), no request validation beyond what the loopback test
 * asserts. Request/response bodies are modeled as UTF-8 strings for test ergonomics.
 */
internal class Http3LoopbackServer(
    private val config: TransportConfig = TransportConfig.Default,
    // When > 0 the server advertises that QPACK dynamic-table capacity, decodes requests through a
    // QpackDecoderDriver, and dynamically compresses responses through a QpackEncoderDriver — making the loopback
    // exercise dynamic QPACK in BOTH directions. 0 (default) keeps the original static-only behaviour.
    private val qpackCapacity: Long = 0,
    // Optional so the many construction sites that never fail stay untouched. Pass it wherever a test
    // needs a server-side protocol violation to survive into the failure report (see [serve]'s catch).
    private val diagnostics: Http3LoopbackDiagnostics? = null,
    private val respond: suspend (Request) -> Response,
) {
    /** A decoded request as seen by the server: the request-line pseudo-headers, fields, and body. */
    data class Request(
        val method: String,
        val path: String,
        val scheme: String,
        val authority: String,
        val headers: List<QpackHeaderField>,
        val body: String,
    )

    /**
     * A canned response the server writes back as HEADERS (+ DATA) then a send-side FIN. The two
     * `malformed*` flags let a test drive the client's RFC 9114 §8 enforcement:
     * [omitStatus] sends a HEADERS frame with no `:status` (a malformed *message* → the client resets
     * the stream with H3_MESSAGE_ERROR), and [dataBeforeHeaders] sends a DATA frame first (an invalid
     * frame *sequence* → the client aborts the connection with H3_FRAME_UNEXPECTED).
     */
    data class Response(
        val status: Int,
        val headers: List<QpackHeaderField> = emptyList(),
        val body: String = "",
        val omitStatus: Boolean = false,
        val dataBeforeHeaders: Boolean = false,
    )

    // The connection's pool, from [serve] on: its memory is what a QUIC stream write takes in place.
    private lateinit var pool: BufferPool

    // Dynamic-QPACK state (only when qpackCapacity > 0). One server instance serves one connection in
    // the tests, so per-instance state is fine. The decoder decodes requests; the encoder (created once
    // the client's SETTINGS reveal its table capacity) compresses responses.
    private val decoderAcks =
        object : QpackDecoderStream(CoroutineScope(EmptyCoroutineContext)) {
            override suspend fun ends(violation: Http3Violation): Unit = throw Http3StreamException(violation)

            override suspend fun write(instruction: QpackDecoderInstruction) = writeQpackDecoderInstruction(instruction)
        }

    private val serverDecoder: QpackDecoderDriver? =
        if (qpackCapacity > 0) QpackDecoderDriver(QpackDecoder(qpackCapacity), decoderAcks) else null

    @Volatile
    private var serverEncoder: QpackEncoderDriver? = null
    private var qpackEncoderStream: H3Stream? = null
    private var qpackDecoderStream: H3Stream? = null
    private val encoderStreamWriteMutex = Mutex()
    // No decoderStreamWriteMutex: [decoderAcks] owns that stream's lock. See [QpackDecoderStream].

    /**
     * Runs the HTTP/3 server role over [connection], one accepted QUIC connection, and returns when it ends: once
     * the connection has ended and every stream's handler has returned.
     */
    suspend fun serve(connection: QuicConnection) {
        val link = QuicLink(connection, config)
        pool = link.pool
        val control = link.openUniStream()
        writeControlStreamHeader(control)
        this.control.complete(control)
        if (qpackCapacity > 0) {
            qpackEncoderStream = link.openUniStream().also { writeStreamType(it, Http3StreamType.QPACK_ENCODER) }
            qpackDecoderStream = link.openUniStream().also { writeStreamType(it, Http3StreamType.QPACK_DECODER) }
        }
        link.acceptEachStream(serverDecoder?.abandonments ?: ReceiveAbandoned.Nobody) { stream -> serveStream(link, stream) }
    }

    private val control = CompletableDeferred<H3Stream>()

    /** Tells the client that no request on stream [firstRefused] or above it is processed (RFC 9114 section 5.2). */
    suspend fun goAway(firstRefused: Long) = writeFrame(control.await(), Http3Frame.GoAway(firstRefused))

    /** One client stream for its life; a failure the arms below do not name is recorded before it escapes. */
    private suspend fun serveStream(
        link: QuicLink,
        stream: H3Stream,
    ) {
        try {
            if (stream.streamId.isUnidirectional) handleUniStream(stream) else handleRequest(link, stream)
        } catch (e: Http3StreamException) {
            // A single stream failing must not take the connection down. It is RECORDED before being
            // swallowed, so a server-side protocol violation leaves a trace in the failure report.
            diagnostics?.recordStreamViolation("S", e)
        } catch (e: Http3TransportException) {
            when (e.failure) {
                // The peer took the CONNECTION down while this stream was mid-flight: the server role's
                // terminal condition, not a failure of it. It is the expected outcome in every test that
                // asserts the client aborts. Recorded, so an unexpected close still names itself.
                is Http3TransportFailure.Gone.ConnectionEnded -> diagnostics?.recordConnectionClose("S", e)
                // The client stopped or reset one stream (cancelling a push, RFC 9114 §7.2.3): stream-scoped.
                is Http3TransportFailure.Gone.PeerStopped,
                is Http3TransportFailure.NotNow.ReadDeadlinePassed,
                is Http3TransportFailure.Gone.WriteDeadlinePassed,
                is Http3TransportFailure.Gone.WriteCut,
                Http3TransportFailure.NotNow.OpenDeadlinePassed,
                is Http3TransportFailure.Gone.ReadingStopped,
                is Http3TransportFailure.ReadRefused,
                is Http3TransportFailure.NotNow.SenderBusy,
                is Http3TransportFailure.NeverThis.TooLarge,
                -> Unit
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            diagnostics?.recordUncaught("S", t)
            throw t
        }
    }

    /**
     * Read a client unidirectional stream's type prefix (RFC 9114 §6.2) and dispatch it, mirroring
     * the client's [Http3Connection] router: what the type-prefix read leaves stays with the stream for the
     * reader after it. The control stream's first SETTINGS frame sizes our encoder; the client's QPACK
     * encoder/decoder streams drive our decoder/encoder when dynamic, else are drained.
     */
    private suspend fun handleUniStream(stream: H3Stream) {
        val frames = Http3StreamReader(stream)
        try {
            when (frames.nextVarInt()) {
                Http3StreamType.CONTROL -> handleControl(frames)
                Http3StreamType.QPACK_ENCODER ->
                    serverDecoder?.let { dec ->
                        val reader = QpackInstructionReader.encoder(stream, pool)
                        while (true) dec.applyEncoderInstruction(reader.next() ?: break)
                    } ?: drain(stream)
                Http3StreamType.QPACK_DECODER ->
                    if (serverDecoder != null) {
                        val reader = QpackInstructionReader.decoder(stream)
                        while (true) {
                            // Read FIRST, then dispatch — a safe call does not evaluate its argument, so the
                            // one-liner this replaces spun at 100% CPU whenever there was no encoder yet.
                            // Same bug, same shape as Http3ServerConnection's; see the comment there.
                            val instruction = reader.next() ?: break
                            serverEncoder?.processDecoderInstruction(instruction)
                        }
                    } else {
                        drain(stream)
                    }
                else -> drain(stream)
            }
        } finally {
            frames.release()
        }
    }

    /** Read the client's control stream: capture its SETTINGS (to size our encoder), then ignore the rest. */
    private suspend fun handleControl(reader: Http3StreamReader) {
        val first = reader.nextFrame()
        if (qpackCapacity > 0 && first is Http3Frame.Settings) {
            val clientMax = Http3Settings(first.entries).qpackMaxTableCapacity
            if (clientMax > 0.bytes) {
                serverEncoder =
                    QpackEncoderDriver(
                        clientMax,
                    ) { writeQpackEncoderInstruction(it) }.also { it.setCapacity(minOf(qpackCapacity.bytes, clientMax)) }
            }
        }
        // The rest of the client's control frames (a MAX_PUSH_ID included, RFC 9114 §7.2.7) are read and ignored.
        while (reader.nextFrame() != null) Unit
    }

    /** Read one request off a client bidi [stream], call [respond], and write the response back. */
    private suspend fun handleRequest(
        link: QuicLink,
        stream: H3Stream,
    ) {
        val reader = Http3StreamReader(stream)
        try {
            val first =
                reader.waiting({ config.readPolicy.toDuration() }) { reader.nextFrame(it) }
                    ?: throw Http3StreamException(Http3Violation.Message.StreamEndedBeforeHeaders(Http3FrameContext.BEFORE_REQUEST_HEADERS))
            if (first !is Http3Frame.Headers) {
                throw Http3StreamException(Http3Violation.Placement.UnexpectedFrame(first.wireType, Http3FrameContext.REQUEST_HEAD))
            }
            val decoder = serverDecoder
            val fields =
                if (decoder != null) {
                    val received =
                        decoder.decodeSection(
                            first.encodedFieldSection,
                            Http3StreamId(stream.streamId.id),
                            pool,
                            BufferFactory.managed(),
                        )
                    received.asList().also { received.release() }
                } else {
                    QpackFieldSectionCodec.decode(first.encodedFieldSection, DecodeContext.Empty.with(QpackScratchPoolKey, pool))
                }
            // Drain request DATA frames (the body) until the client's FIN ends the stream.
            val body = StringBuilder()
            while (true) {
                val frame = reader.waiting({ config.readPolicy.toDuration() }) { reader.nextFrame(it) } ?: break
                if (frame is Http3Frame.Data) {
                    body.append(frame.payload.readText(frame.payload.remaining()))
                }
            }
            val request =
                Request(
                    method = pseudo(fields, ":method"),
                    path = pseudo(fields, ":path"),
                    scheme = pseudo(fields, ":scheme"),
                    authority = pseudo(fields, ":authority"),
                    headers = fields.filterNot { it.name.startsWith(":") },
                    body = body.toString(),
                )
            val response = respond(request)
            writeResponse(stream, response)
        } finally {
            reader.release()
        }
    }

    /** Write the response HEADERS (`:status` first) + an optional DATA frame, then FIN the send side. */
    private suspend fun writeResponse(
        stream: H3Stream,
        response: Response,
    ) {
        // Malformed-sequence injection: a DATA frame before any HEADERS is an invalid request-stream
        // sequence (RFC 9114 §4.1) the client must treat as a connection error.
        if (response.dataBeforeHeaders) {
            val stray = config.bufferFactory.allocate(4.bytes)
            stray.writeText("oops", Utf8.Strict)
            stray.resetForRead()
            try {
                writeFrame(stream, Http3Frame.Data(stray))
            } finally {
                stray.freeIfNeeded()
            }
        }
        val fields =
            buildList {
                if (!response.omitStatus) add(QpackHeaderField(":status", response.status.toString()))
                addAll(response.headers)
            }
        val encoder = serverEncoder
        val sectionBuffer =
            if (encoder != null) {
                encoder.encodeSection(fields, Http3StreamId(stream.streamId.id), pool).payload
            } else {
                val sectionSize = QpackFieldSectionCodec.wireSize(fields, EncodeContext.Empty).min
                pool.allocate(sectionSize).also {
                    QpackFieldSectionCodec.encode(it, fields, EncodeContext.Empty)
                    it.resetForRead()
                }
            }
        try {
            writeFrame(stream, Http3Frame.Headers(sectionBuffer))
        } finally {
            sectionBuffer.freeIfNeeded()
        }
        if (response.body.isNotEmpty()) {
            // Test bodies are ASCII, so byte length == char length; allocate exactly that.
            val bodyBuffer = config.bufferFactory.allocate(response.body.length.bytes)
            try {
                bodyBuffer.writeText(response.body, Utf8.Strict)
                bodyBuffer.resetForRead()
                writeFrame(stream, Http3Frame.Data(bodyBuffer))
            } finally {
                bodyBuffer.freeIfNeeded()
            }
        }
        stream.finish()
    }

    /** Control stream: the type prefix `0x00` immediately followed by the SETTINGS frame. */
    private suspend fun writeControlStreamHeader(control: H3Stream) {
        val settings =
            Http3Frame.Settings(
                listOf(
                    Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L),
                    Http3Setting(Http3SettingId.QPACK_BLOCKED_STREAMS, 0L),
                ),
            )
        val frameSize = HandwrittenHttp3FrameCodec.wireSize(settings, EncodeContext.Empty).min
        val buffer = pool.allocate(VarIntCodec.encodedLength(Http3StreamType.CONTROL).bytes + frameSize)
        try {
            VarIntCodec.encode(buffer, Http3StreamType.CONTROL, EncodeContext.Empty)
            HandwrittenHttp3FrameCodec.encode(buffer, settings, EncodeContext.Empty)
            buffer.resetForRead()
            control.send(buffer, Bytes, SendEnd.More, control.writePolicy)
        } finally {
            buffer.freeIfNeeded()
        }
    }

    /** Encode [frame] into a pooled buffer and write the whole frame to [stream]. */
    private suspend fun writeFrame(
        stream: H3Stream,
        frame: Http3Frame,
    ) {
        val size = HandwrittenHttp3FrameCodec.wireSize(frame, EncodeContext.Empty).min
        val buffer = pool.allocate(size)
        try {
            HandwrittenHttp3FrameCodec.encode(buffer, frame, EncodeContext.Empty)
            buffer.resetForRead()
            stream.send(buffer, Bytes, SendEnd.More, stream.writePolicy)
        } finally {
            buffer.freeIfNeeded()
        }
    }

    /** Writes a bare unidirectional stream-type prefix (RFC 9114 §6.2). */
    private suspend fun writeStreamType(
        stream: H3Stream,
        type: Long,
    ) {
        val buffer = pool.allocate((VarIntCodec.encodedLength(type)).bytes)
        try {
            VarIntCodec.encode(buffer, type, EncodeContext.Empty)
            buffer.resetForRead()
            stream.send(buffer, Bytes, SendEnd.More, stream.writePolicy)
        } finally {
            buffer.freeIfNeeded()
        }
    }

    private suspend fun writeQpackEncoderInstruction(instruction: QpackEncoderInstruction) {
        val stream = qpackEncoderStream ?: return
        val capacity =
            when (instruction) {
                is QpackEncoderInstruction.InsertWithNameRef -> 32 + instruction.value.utf8Size()
                is QpackEncoderInstruction.InsertWithLiteralName ->
                    32 + instruction.name.utf8Size() + instruction.value.utf8Size()
                else -> 32
            }
        val buffer = pool.allocate(capacity.bytes)
        try {
            QpackEncoderInstructionCodec.encode(buffer, instruction)
            buffer.resetForRead()
            encoderStreamWriteMutex.withLock { stream.send(buffer, Bytes, SendEnd.More, stream.writePolicy) }
        } finally {
            buffer.freeIfNeeded()
        }
    }

    private suspend fun writeQpackDecoderInstruction(instruction: QpackDecoderInstruction): DecoderStreamWrite {
        val stream = qpackDecoderStream ?: return DecoderStreamWrite.NotSent(DecoderStreamWrite.NotSentReason.StreamNotOpen)
        val buffer = pool.allocate(16.bytes)
        try {
            QpackDecoderInstructionCodec.encode(buffer, instruction)
            buffer.resetForRead()
            // Already serialized by [decoderAcks]'s lock — this is called only from its `write`.
            stream.send(buffer, Bytes, SendEnd.More, stream.writePolicy)
        } finally {
            buffer.freeIfNeeded()
        }
        return DecoderStreamWrite.Sent
    }

    /** Reads and discards a unidirectional stream's bytes until end-of-stream or reset. */
    private suspend fun drain(stream: H3Stream) {
        stream.discardToEnd()
    }

    private fun pseudo(
        fields: List<QpackHeaderField>,
        name: String,
    ): String =
        fields.firstOrNull { it.name == name }?.value
            ?: throw Http3StreamException(Http3Violation.PseudoHeaders.MissingPseudoHeader(name))
}
