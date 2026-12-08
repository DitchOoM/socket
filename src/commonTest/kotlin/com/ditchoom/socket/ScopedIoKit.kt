package com.ditchoom.socket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.PeekResult
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.socket.io.ChunkReads
import com.ditchoom.socket.io.NotNow
import com.ditchoom.outcome.LossKind
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

internal fun bytesOf(text: String): PlatformBuffer =
    BufferFactory.Default.allocate(text.length).also {
        for (c in text) it.writeByte(c.code.toByte())
        it.resetForRead()
    }

/** Chunks a test sends by hand; counts each one's give-backs. */
internal class ScriptedChunks : ChunkReads {
    private var undelivered: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    private val arrivals = Channel<ReadBuffer>(Channel.UNLIMITED) { undelivered = it }
    private val end = Channel<ReadResult>(Channel.UNLIMITED)
    val given = mutableListOf<ReadBuffer>()
    val back = mutableListOf<ReadBuffer>()

    fun send(text: String) {
        arrivals.trySend(bytesOf(text))
    }

    fun end(with: ReadResult) {
        end.trySend(with)
        arrivals.close()
    }

    /** The link's reads end with [thrown], a wait included. */
    fun fail(thrown: SocketException) {
        arrivals.close(thrown)
    }

    override fun now(): Any = arrivals.tryReceive().getOrNull()?.also { given += it } ?: NotNow

    override suspend fun next(deadline: Duration): ReadResult {
        val got = withTimeoutOrNull(deadline) { arrivals.receiveCatching() }
        val late = if (got == null) late() else ReadBuffer.EMPTY_BUFFER
        return when {
            late.hasRemaining() -> ReadResult.Data(late)
            got == null -> throw SocketTimeoutException(TimeoutContext.Read(deadline), LocalStall.Unsupported)
            got.exceptionOrNull() is SocketException -> throw got.exceptionOrNull()!!
            got.isClosed -> end.receive().also { end.trySend(it) }
            else -> ReadResult.Data(got.getOrThrow().also { given += it })
        }
    }

    override fun late(): ReadBuffer {
        val late = undelivered
        undelivered = ReadBuffer.EMPTY_BUFFER
        if (late.hasRemaining()) given += late
        return late
    }

    override fun giveBack(bytes: ReadBuffer) {
        back += bytes
    }
}

@OptIn(InternalSocketApi::class)
internal class ScriptedIn(
    val chunks: ScriptedChunks = ScriptedChunks(),
    override val readPolicy: ReadPolicy = ReadPolicy.UntilClosed,
) : ByteIn {
    override val scopedReads = ScopedReads(chunks)
}

/** Text behind its length in two bytes. */
internal object TextCodec : Codec<String> {
    override fun encode(
        buffer: WriteBuffer,
        value: String,
        context: EncodeContext,
    ) {
        buffer.writeShort(value.length.toShort())
        for (c in value) buffer.writeByte(c.code.toByte())
    }

    override fun wireSize(
        value: String,
        context: EncodeContext,
    ): WireSize = WireSize.exact(2 + value.length)

    override fun peekFrameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): PeekResult =
        if (stream.available() < baseOffset + 2) {
            PeekResult.NeedsMoreData
        } else {
            PeekResult.Complete(2 + (stream.peekShort(baseOffset).toInt() and 0xFFFF))
        }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): String {
        val length = buffer.readShort().toInt() and 0xFFFF
        val text = buffer.readString(length)
        if (text == REFUSED) throw RefusedText()
        return text
    }

    const val REFUSED = "refused"
}

internal class RefusedText : IllegalStateException()

/** [TextCodec]'s frames, decoded to the very buffer the decoder was given: what a lazy view keeps. */
internal object ViewCodec : Codec<ReadBuffer> {
    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) = buffer.write(value)

    override fun wireSize(
        value: ReadBuffer,
        context: EncodeContext,
    ): WireSize = WireSize.exact(value.remaining())

    override fun peekFrameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): PeekResult = TextCodec.peekFrameSize(stream, baseOffset)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): ReadBuffer = buffer
}

internal fun framed(text: String): String = "${(text.length shr 8).toChar()}${(text.length and 0xFF).toChar()}$text"

/**
 * A link whose peer a test plays, so the read tests run over every engine that has scoped reads: the one that hands out
 * chunks by hand and counts them, and [MemoryLink], which is what the testkit's `FakeClientSocket` is made of.
 */
@OptIn(InternalSocketApi::class)
internal interface LinkRig {
    val link: ByteIn

    /** The peer sends [text] as one chunk, a char a byte. */
    fun send(text: String)

    /** After what was sent, the peer ends the link: [ReadResult.End] or [ReadResult.Reset]. */
    fun end(with: ReadResult)

    /** After what was sent, the link is lost. */
    fun fail(thrown: SocketException)

    /** The deprecated owned read, waiting for ever. */
    suspend fun owned(): ReadResult

    /** What the engine counts of the chunks it gave out; an engine that does not count passes these. */
    fun everyChunkWentBack(message: String = "")

    fun noChunkWentBack(message: String)

    fun someChunkWentBack()

    fun chunksTaken(): Int
}

@OptIn(InternalSocketApi::class)
internal class ScriptedRig(
    private val chunks: ScriptedChunks = ScriptedChunks(),
) : LinkRig {
    override val link = ScriptedIn(chunks)

    override fun send(text: String) = chunks.send(text)

    override fun end(with: ReadResult) = chunks.end(with)

    override fun fail(thrown: SocketException) = chunks.fail(thrown)

    override suspend fun owned(): ReadResult = link.scopedReads.owned { chunks.next(Duration.INFINITE) }

    override fun everyChunkWentBack(message: String) = assertEquals(chunks.given.toList(), chunks.back.toList(), message)

    override fun noChunkWentBack(message: String) = assertTrue(chunks.back.isEmpty(), message)

    override fun someChunkWentBack() = assertFalse(chunks.back.isEmpty())

    override fun chunksTaken(): Int = chunks.given.size
}

@OptIn(InternalSocketApi::class)
internal class MemoryRig(
    private val memory: MemoryLink = MemoryLink(),
) : LinkRig {
    override val link =
        object : ByteIn {
            override val readPolicy = ReadPolicy.UntilClosed
            override val scopedReads get() = memory.scopedReads
        }

    override fun send(text: String) = memory.enqueue(bytesOf(text))

    override fun end(with: ReadResult) =
        when (with) {
            ReadResult.End -> memory.finish()
            ReadResult.Reset -> memory.reset()
            is ReadResult.Data -> error("not an end")
        }

    override fun fail(thrown: SocketException) = memory.lose(LossKind.Other)

    override suspend fun owned(): ReadResult = memory.read(Duration.INFINITE)

    override fun everyChunkWentBack(message: String) = Unit

    override fun noChunkWentBack(message: String) = Unit

    override fun someChunkWentBack() = Unit

    override fun chunksTaken(): Int = 0
}
