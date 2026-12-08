package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.http3.codec.HandwrittenHttp3FrameCodec
import com.ditchoom.socket.http3.codec.Http3Frame
import com.ditchoom.socket.http3.codec.Http3Setting
import com.ditchoom.socket.http3.codec.Http3StreamType
import com.ditchoom.socket.http3.codec.QpackFieldSectionCodec
import com.ditchoom.socket.http3.codec.QpackHeaderField
import com.ditchoom.socket.quic.QuicIncomingStream
import com.ditchoom.socket.quic.QuicSendStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Wire bytes of HTTP/3 messages for tests that script a peer: static-table QPACK sections (so any field name encodes) in frames. */
internal object H3Wire {
    fun ints(buffer: ReadBuffer): List<Int> = (0 until buffer.remaining()).map { buffer.readByte().toInt() and 0xFF }

    fun frame(frame: Http3Frame): List<Int> {
        // Sized to the frame (a wasm linear buffer is never garbage collected, so a fixed 1 MiB each call exhausts it), then freed.
        val size = HandwrittenHttp3FrameCodec.wireSize(frame, EncodeContext.Empty).fold({ it }) { error("wire size not exact") }
        val buf = BufferFactory.Default.allocate(size.coerceAtLeast(1))
        try {
            HandwrittenHttp3FrameCodec.encode(buf, frame, EncodeContext.Empty)
            buf.resetForRead()
            return ints(buf)
        } finally {
            buf.freeNativeMemory()
        }
    }

    fun section(fields: List<QpackHeaderField>): PlatformBuffer {
        val size = QpackFieldSectionCodec.wireSize(fields, EncodeContext.Empty).fold({ it }) { error("wire size not exact") }
        val buf = BufferFactory.Default.allocate(size.coerceAtLeast(1))
        QpackFieldSectionCodec.encode(buf, fields, EncodeContext.Empty)
        buf.resetForRead()
        return buf
    }

    fun headers(vararg fields: Pair<String, String>) = headers(fields.map { QpackHeaderField(it.first, it.second) })

    fun headers(fields: List<QpackHeaderField>): List<Int> {
        val section = section(fields)
        try {
            return frame(Http3Frame.Headers(section))
        } finally {
            section.freeNativeMemory()
        }
    }

    fun data(text: String): List<Int> {
        val buf = BufferFactory.Default.allocate(text.length.coerceAtLeast(1))
        try {
            buf.writeString(text, Charset.UTF8)
            buf.resetForRead()
            return frame(Http3Frame.Data(buf))
        } finally {
            buf.freeNativeMemory()
        }
    }

    /** A DATA frame head promising [promised] bytes, followed by only [text]: the frame the peer then cuts short. */
    fun dataCutShort(
        promised: Int,
        text: String,
    ): List<Int> = listOf(0x00, promised) + text.map { it.code }

    fun chunk(
        bytes: List<Int>,
        from: BufferFactory = BufferFactory.Default,
    ): ReadResult {
        val buf = from.allocate(bytes.size.coerceAtLeast(1))
        for (b in bytes) buf.writeByte(b.toByte())
        buf.resetForRead()
        return ReadResult.Data(buf)
    }

    /** A peer control stream: its type prefix and SETTINGS, then open for the connection's life. */
    fun control(
        id: Long,
        vararg settings: Http3Setting,
    ): QuicIncomingStream = control(id, BufferFactory.Default, *settings)

    /** [control], its bytes allocated from [chunks]. */
    fun control(
        id: Long,
        chunks: BufferFactory,
        vararg settings: Http3Setting,
    ): QuicIncomingStream =
        peerStream(
            id,
            OpenCriticalStream(listOf(Http3StreamType.CONTROL.toInt()) + frame(Http3Frame.Settings(settings.toList())), chunks = chunks),
        )
}

/** How a [ScriptedPeer]'s reads end once its chunks are delivered. */
internal sealed interface PeerEnd {
    data object Fin : PeerEnd

    data class Reset(
        val code: Long,
    ) : PeerEnd
}

/** A peer stream that delivers [pieces] in order, then [end], and records how the endpoint ended its side. */
internal class ScriptedPeer(
    pieces: List<List<Int>>,
    private val end: PeerEnd = PeerEnd.Fin,
    /** Where the chunks the peer delivers come from: the stream owns each one it is handed. */
    private val chunks: BufferFactory = BufferFactory.Default,
) : ByteStream,
    PeerSees {
    private val script = ArrayDeque(pieces.filter { it.isNotEmpty() })
    var resetCode: Long? = null
        private set
    var stopCode: Long? = null
        private set

    /** What the endpoint wrote to the stream, byte by byte. */
    val written = mutableListOf<Int>()

    /** Whether the peer's FIN reached the endpoint: both directions then ended, and there is nothing left to reset. */
    var finDelivered = false
        private set
    override val isOpen: Boolean get() = true
    override val readPolicy: ReadPolicy = ReadPolicy.Bounded(15.seconds)
    override val writePolicy: WritePolicy = WritePolicy.Bounded(15.seconds)

    override suspend fun read(deadline: Duration): ReadResult =
        script.removeFirstOrNull()?.let { H3Wire.chunk(it, chunks) }
            ?: when (val e = end) {
                PeerEnd.Fin -> ReadResult.End.also { finDelivered = true }
                is PeerEnd.Reset -> throw PeerStreamReset(e.code)
            }

    override suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): BytesWritten {
        val n = buffer.remaining()
        repeat(n) { written += buffer.readByte().toInt() and 0xFF }
        return BytesWritten(n)
    }

    override fun written(
        bytes: ReadBuffer,
        fin: Boolean,
    ) {
        repeat(bytes.remaining()) { written += bytes.readByte().toInt() and 0xFF }
    }

    override suspend fun close() = Unit

    override fun reset(code: Long) {
        resetCode = code
    }

    override fun stopped(code: Long) {
        stopCode = code
    }

    /** The code the endpoint ended the stream with, in either direction. */
    val endedWith: Long? get() = resetCode ?: stopCode
}

/** The three uni streams an endpoint opens (control, QPACK encoder, QPACK decoder), as sinks, with the ids of its role. */
internal fun uniSinks(vararg ids: Long): ArrayDeque<QuicSendStream> = ArrayDeque(ids.map { FakeSend(it, ScriptedPeer(emptyList())) })

internal val clientUniIds = longArrayOf(2, 6, 10)
internal val serverUniIds = longArrayOf(3, 7, 11)
