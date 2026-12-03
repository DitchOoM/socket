package com.ditchoom.socket.http3

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.writeFully
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.utf8Size
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.http3.codec.DecoderStreamWrite
import com.ditchoom.socket.http3.codec.HandwrittenHttp3FrameCodec
import com.ditchoom.socket.http3.codec.Http3Frame
import com.ditchoom.socket.http3.codec.Http3FrameContext
import com.ditchoom.socket.http3.codec.Http3Setting
import com.ditchoom.socket.http3.codec.Http3SettingId
import com.ditchoom.socket.http3.codec.Http3StreamException
import com.ditchoom.socket.http3.codec.Http3StreamId
import com.ditchoom.socket.http3.codec.Http3StreamReader
import com.ditchoom.socket.http3.codec.Http3StreamType
import com.ditchoom.socket.http3.codec.Http3Violation
import com.ditchoom.socket.http3.codec.QpackDecoder
import com.ditchoom.socket.http3.codec.QpackDecoderInstruction
import com.ditchoom.socket.http3.codec.QpackDecoderInstructionCodec
import com.ditchoom.socket.http3.codec.QpackDecoderStream
import com.ditchoom.socket.http3.codec.QpackEncoder
import com.ditchoom.socket.http3.codec.QpackEncoderInstruction
import com.ditchoom.socket.http3.codec.QpackEncoderInstructionCodec
import com.ditchoom.socket.http3.codec.QpackFieldSectionCodec
import com.ditchoom.socket.http3.codec.QpackHeaderField
import com.ditchoom.socket.http3.codec.QpackInstructionReader
import com.ditchoom.socket.http3.codec.QpackScratchPoolKey
import com.ditchoom.socket.http3.codec.VarIntCodec
import com.ditchoom.socket.http3.codec.wireType
import com.ditchoom.socket.quic.QuicConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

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
 *     frame(s) and FINs the send side ([H3Stream.shutdownSend]).
 *
 * With [qpackCapacity] > 0 the server also speaks **dynamic QPACK** (RFC 9204): it advertises the
 * capacity, decodes requests through a [QpackDecoder] fed by the client's encoder stream, and
 * compresses responses through a [QpackEncoder] (sized to the client's advertised table) — so the
 * loopback exercises dynamic QPACK in both directions. With capacity 0 (default) it stays static-only.
 *
 * Intentionally minimal otherwise: no server push, no request validation beyond what the loopback test
 * asserts. Request/response bodies are modeled as UTF-8 strings for test ergonomics.
 */
internal class Http3LoopbackServer(
    private val config: TransportConfig = TransportConfig(),
    // When > 0 the server advertises that QPACK dynamic-table capacity, decodes requests through a
    // QpackDecoder, and dynamically compresses responses through a QpackEncoder — making the loopback
    // exercise dynamic QPACK in BOTH directions. 0 (default) keeps the original static-only behaviour.
    private val qpackCapacity: Long = 0,
    // Server push (RFC 9114 §4.6): the pushes to send for a given request. Each emits a PUSH_PROMISE on
    // the request stream plus a push stream carrying the pushed response. Only sent if the client
    // enabled push (sent MAX_PUSH_ID) and the allocated push id is within its advertised limit. The
    // promise field section is QPACK static-only (RIC=0), which the client's decoder reads either way.
    private val serverPushes: suspend (Request) -> List<Push> = { emptyList() },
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

    /** A server push (RFC 9114 §4.6): the promised request line + the response carried on the push stream. */
    data class Push(
        val method: String = "GET",
        val scheme: String = "https",
        val authority: String,
        val path: String,
        val promisedHeaders: List<QpackHeaderField> = emptyList(),
        val response: Response,
    )

    // The connection's pool, from [serve] on: its memory is what a QUIC stream write takes in place.
    private lateinit var pool: BufferPool

    // Dynamic-QPACK state (only when qpackCapacity > 0). One server instance serves one connection in
    // the tests, so per-instance state is fine. The decoder decodes requests; the encoder (created once
    // the client's SETTINGS reveal its table capacity) compresses responses.
    private val decoderAcks =
        object : QpackDecoderStream() {
            override suspend fun write(instruction: QpackDecoderInstruction) = writeQpackDecoderInstruction(instruction)
        }

    private val serverDecoder: QpackDecoder? =
        if (qpackCapacity > 0) QpackDecoder(qpackCapacity, decoderAcks) else null

    @Volatile
    private var serverEncoder: QpackEncoder? = null
    private var qpackEncoderStream: H3Stream? = null
    private var qpackDecoderStream: H3Stream? = null
    private val encoderStreamWriteMutex = Mutex()
    // No decoderStreamWriteMutex: [decoderAcks] owns that stream's lock. See [QpackDecoderStream].

    // Push state: the client's advertised MAX_PUSH_ID (-1 until/unless it enables push), and the next
    // server-allocated push id. The server may use ids 0..clientMaxPushId.
    @Volatile
    private var clientMaxPushId: Long = -1
    private val pushIdMutex = Mutex()
    private var nextPushId = 0L

    /**
     * Runs the HTTP/3 server role over [connection], one accepted QUIC connection, and returns when it ends: once
     * the connection has ended and every stream's handler has returned.
     */
    suspend fun serve(connection: QuicConnection) {
        val link = QuicLink(connection, config)
        pool = link.pool
        writeControlStreamHeader(link.openUniStream())
        if (qpackCapacity > 0) {
            qpackEncoderStream = link.openUniStream().also { writeStreamType(it, Http3StreamType.QPACK_ENCODER) }
            qpackDecoderStream = link.openUniStream().also { writeStreamType(it, Http3StreamType.QPACK_DECODER) }
        }
        link.handleStreams { stream -> serveStream(link, stream) }
    }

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
                is Http3TransportFailure.ConnectionEnded -> diagnostics?.recordConnectionClose("S", e)
                // The client stopped or reset one stream (cancelling a push, RFC 9114 §7.2.3): stream-scoped.
                is Http3TransportFailure.PeerStopped,
                is Http3TransportFailure.ReadDeadlinePassed,
                is Http3TransportFailure.WriteDeadlinePassed,
                Http3TransportFailure.OpenDeadlinePassed,
                is Http3TransportFailure.ReadingStopped,
                is Http3TransportFailure.ReadRefused,
                is Http3TransportFailure.SenderBusy,
                is Http3TransportFailure.TooLarge,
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
     * the client's [Http3Connection] router (sharing one [StreamProcessor] so the type-prefix read
     * doesn't drop buffered payload). The control stream's first SETTINGS frame sizes our encoder; the
     * client's QPACK encoder/decoder streams drive our decoder/encoder when dynamic, else are drained.
     */
    private suspend fun handleUniStream(stream: H3Stream) {
        val processor = StreamProcessor.create(pool, ByteOrder.BIG_ENDIAN)
        try {
            when (Http3StreamReader(stream, processor).nextVarInt()) {
                Http3StreamType.CONTROL -> handleControl(Http3StreamReader(stream, processor))
                Http3StreamType.QPACK_ENCODER ->
                    serverDecoder?.let { dec ->
                        val reader = QpackInstructionReader.encoder(stream, processor, pool)
                        while (true) dec.applyEncoderInstruction(reader.next(config.readPolicy.toDeadline()) ?: break)
                    } ?: drain(stream)
                Http3StreamType.QPACK_DECODER ->
                    if (serverDecoder != null) {
                        val reader = QpackInstructionReader.decoder(stream, processor)
                        while (true) {
                            // Read FIRST, then dispatch — a safe call does not evaluate its argument, so the
                            // one-liner this replaces spun at 100% CPU whenever there was no encoder yet.
                            // Same bug, same shape as Http3ServerConnection's; see the comment there.
                            val instruction = reader.next(config.readPolicy.toDeadline()) ?: break
                            serverEncoder?.processDecoderInstruction(instruction)
                        }
                    } else {
                        drain(stream)
                    }
                else -> drain(stream)
            }
        } finally {
            processor.release()
        }
    }

    /** Read the client's control stream: capture its SETTINGS (to size our encoder), then ignore the rest. */
    private suspend fun handleControl(reader: Http3StreamReader) {
        val first = reader.nextFrame()
        if (qpackCapacity > 0 && first is Http3Frame.Settings) {
            val clientMax = Http3Settings(first.entries).qpackMaxTableCapacity
            if (clientMax > 0) {
                serverEncoder =
                    QpackEncoder(clientMax) { writeQpackEncoderInstruction(it) }.also { it.setCapacity(minOf(qpackCapacity, clientMax)) }
            }
        }
        // Capture MAX_PUSH_ID so we know whether (and how much) the client lets us push; ignore the rest.
        while (true) {
            val frame = reader.nextFrame() ?: break
            if (frame is Http3Frame.MaxPushId) clientMaxPushId = frame.pushId
        }
    }

    /** Read one request off a client bidi [stream], call [respond], and write the response (+ pushes) back. */
    private suspend fun handleRequest(
        link: QuicLink,
        stream: H3Stream,
    ) {
        val reader = Http3StreamReader.create(stream, pool)
        try {
            val first =
                reader.nextFrame(config.readPolicy.toDeadline())
                    ?: throw Http3StreamException(Http3Violation.StreamEndedBeforeHeaders(Http3FrameContext.BEFORE_REQUEST_HEADERS))
            if (first !is Http3Frame.Headers) {
                throw Http3StreamException(Http3Violation.UnexpectedFrame(first.wireType, Http3FrameContext.REQUEST_HEAD))
            }
            val decoder = serverDecoder
            val fields =
                if (decoder != null) {
                    decoder.decodeSection(first.encodedFieldSection, Http3StreamId(stream.streamId.id), pool)
                } else {
                    QpackFieldSectionCodec.decode(
                        first.encodedFieldSection,
                        com.ditchoom.buffer.codec.DecodeContext.Empty
                            .with(QpackScratchPoolKey, pool),
                    )
                }
            // Drain request DATA frames (the body) until the client's FIN ends the stream.
            val body = StringBuilder()
            while (true) {
                val frame = reader.nextFrame(config.readPolicy.toDeadline()) ?: break
                if (frame is Http3Frame.Data) {
                    body.append(frame.payload.readString(frame.payload.remaining(), Charset.UTF8))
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
            // Allocate push ids within the client's limit, emit a PUSH_PROMISE for each on the request
            // stream BEFORE the response (RFC 9114 §7.2.5), write the response, then open the push streams.
            val allocated = allocatePushes(if (clientMaxPushId >= 0) serverPushes(request) else emptyList())
            for ((pushId, push) in allocated) writePushPromise(stream, pushId, push)
            writeResponse(stream, response)
            for ((pushId, push) in allocated) {
                try {
                    writePushStream(link, pushId, push)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Http3TransportException) {
                    // Client cancelled this push (STOP_SENDING) — abandon just this push stream and
                    // continue emitting the others; the request response was already written above.
                }
            }
        } finally {
            reader.release()
        }
    }

    /** Assign sequential push ids (0,1,…) to [pushes], stopping at the client's advertised maximum. */
    private suspend fun allocatePushes(pushes: List<Push>): List<Pair<Long, Push>> {
        val allocated = mutableListOf<Pair<Long, Push>>()
        for (push in pushes) {
            val id = pushIdMutex.withLock { if (nextPushId > clientMaxPushId) -1L else nextPushId++ }
            if (id < 0) break
            allocated += id to push
        }
        return allocated
    }

    /** Write a PUSH_PROMISE frame (RFC 9114 §7.2.5) on the request [stream] — promised request, static QPACK. */
    private suspend fun writePushPromise(
        stream: H3Stream,
        pushId: Long,
        push: Push,
    ) {
        val section = encodePromisedFields(push)
        try {
            writeFrame(stream, Http3Frame.PushPromise(pushId, section))
        } finally {
            section.freeIfNeeded()
        }
    }

    /** Open a push stream (type 0x01 + Push ID, RFC 9114 §4.6) and write the pushed response on it. */
    private suspend fun writePushStream(
        link: QuicLink,
        pushId: Long,
        push: Push,
    ) {
        val pushStream = link.openUniStream()
        val header = pool.allocate(VarIntCodec.encodedLength(Http3StreamType.PUSH) + VarIntCodec.encodedLength(pushId))
        try {
            VarIntCodec.encode(header, Http3StreamType.PUSH, EncodeContext.Empty)
            VarIntCodec.encode(header, pushId, EncodeContext.Empty)
            header.resetForRead()
            pushStream.writeFully(header, config.writePolicy.toDeadline())
        } finally {
            header.freeIfNeeded()
        }
        writeResponse(pushStream, push.response)
    }

    /** Encode a promised request's pseudo-headers + headers as a QPACK static field section. */
    private fun encodePromisedFields(push: Push): ReadBuffer {
        val fields =
            buildList {
                add(QpackHeaderField(":method", push.method))
                add(QpackHeaderField(":scheme", push.scheme))
                add(QpackHeaderField(":authority", push.authority))
                add(QpackHeaderField(":path", push.path))
                addAll(push.promisedHeaders)
            }
        val size = (QpackFieldSectionCodec.wireSize(fields, EncodeContext.Empty) as WireSize.Exact).bytes
        return pool.allocate(size).also {
            QpackFieldSectionCodec.encode(it, fields, EncodeContext.Empty)
            it.resetForRead()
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
            val stray = config.bufferFactory.allocate(4)
            stray.writeString("oops", Charset.UTF8)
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
                encoder.encodeSection(fields, Http3StreamId(stream.streamId.id), pool)
            } else {
                val sectionSize = (QpackFieldSectionCodec.wireSize(fields, EncodeContext.Empty) as WireSize.Exact).bytes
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
            val bodyBuffer = config.bufferFactory.allocate(response.body.length)
            try {
                bodyBuffer.writeString(response.body, Charset.UTF8)
                bodyBuffer.resetForRead()
                writeFrame(stream, Http3Frame.Data(bodyBuffer))
            } finally {
                bodyBuffer.freeIfNeeded()
            }
        }
        stream.shutdownSend()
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
        val frameSize = (HandwrittenHttp3FrameCodec.wireSize(settings, EncodeContext.Empty) as WireSize.Exact).bytes
        val buffer = pool.allocate(VarIntCodec.encodedLength(Http3StreamType.CONTROL) + frameSize)
        try {
            VarIntCodec.encode(buffer, Http3StreamType.CONTROL, EncodeContext.Empty)
            HandwrittenHttp3FrameCodec.encode(buffer, settings, EncodeContext.Empty)
            buffer.resetForRead()
            control.writeFully(buffer, config.writePolicy.toDeadline())
        } finally {
            buffer.freeIfNeeded()
        }
    }

    /** Encode [frame] into a pooled buffer and write the whole frame to [stream]. */
    private suspend fun writeFrame(
        stream: H3Stream,
        frame: Http3Frame,
    ) {
        val size = (HandwrittenHttp3FrameCodec.wireSize(frame, EncodeContext.Empty) as WireSize.Exact).bytes
        val buffer = pool.allocate(size)
        try {
            HandwrittenHttp3FrameCodec.encode(buffer, frame, EncodeContext.Empty)
            buffer.resetForRead()
            stream.writeFully(buffer, config.writePolicy.toDeadline())
        } finally {
            buffer.freeIfNeeded()
        }
    }

    /** Writes a bare unidirectional stream-type prefix (RFC 9114 §6.2). */
    private suspend fun writeStreamType(
        stream: H3Stream,
        type: Long,
    ) {
        val buffer = pool.allocate(VarIntCodec.encodedLength(type))
        try {
            VarIntCodec.encode(buffer, type, EncodeContext.Empty)
            buffer.resetForRead()
            stream.writeFully(buffer, config.writePolicy.toDeadline())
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
        val buffer = pool.allocate(capacity)
        try {
            QpackEncoderInstructionCodec.encode(buffer, instruction)
            buffer.resetForRead()
            encoderStreamWriteMutex.withLock { stream.writeFully(buffer, config.writePolicy.toDeadline()) }
        } finally {
            buffer.freeIfNeeded()
        }
    }

    private suspend fun writeQpackDecoderInstruction(instruction: QpackDecoderInstruction): DecoderStreamWrite {
        val stream = qpackDecoderStream ?: return DecoderStreamWrite.NotSent(DecoderStreamWrite.NotSentReason.StreamNotOpen)
        val buffer = pool.allocate(16)
        try {
            QpackDecoderInstructionCodec.encode(buffer, instruction)
            buffer.resetForRead()
            // Already serialized by [decoderAcks]'s lock — this is called only from its `write`.
            stream.writeFully(buffer, config.writePolicy.toDeadline())
        } finally {
            buffer.freeIfNeeded()
        }
        return DecoderStreamWrite.Sent
    }

    /** Reads and discards a unidirectional stream's bytes until end-of-stream or reset. */
    private suspend fun drain(stream: H3Stream) {
        while (true) {
            when (val result = stream.read(config.readPolicy.toDeadline())) {
                is ReadResult.Data -> result.buffer.freeIfNeeded()
                ReadResult.End, ReadResult.Reset -> return
            }
        }
    }

    private fun pseudo(
        fields: List<QpackHeaderField>,
        name: String,
    ): String =
        fields.firstOrNull { it.name == name }?.value
            ?: throw Http3StreamException(Http3Violation.MissingPseudoHeader(name, inPushPromise = false))
}
