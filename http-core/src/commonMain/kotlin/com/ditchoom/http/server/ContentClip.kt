package com.ditchoom.http.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.first
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedSends
import com.ditchoom.outcome.LengthMismatch

/**
 * What a response does with the content its handler gives it, the same in every HTTP version (RFC 9110 sections 6.4.1, 9.3.2):
 * a response to HEAD has none on the wire, and the handler runs as it would for GET, so its content is [Drop]ped and every write succeeds;
 * a 204 or a 304 has none, and content given to one is the handler's mistake: it is [Refuse]d, with a [LengthMismatch] of nothing declared
 * and the bytes offered, and nothing of it is written.
 */
@InternalHttpApi
public sealed interface ContentClip {
    /** The content goes on the wire. */
    public object Pass : ContentClip

    /** The content is taken and dropped: a response to HEAD. */
    public object Drop : ContentClip

    /** The content is refused: a status that forbids it. */
    public object Refuse : ContentClip

    public companion object {
        /** What [head], the answer to a request made with [method], does with its content. */
        public fun of(
            method: Method,
            head: ResponseHead,
        ): ContentClip =
            when {
                head.status.forbidsContent -> Refuse
                method == Method.Head -> Drop
                else -> Pass
            }
    }
}

/** Why [bytes] of content cannot go with a status that has none. */
@InternalHttpApi
public fun noContentFor(bytes: Long): LengthMismatch = LengthMismatch(0L, bytes)

/**
 * [head] for the answer to HEAD whose content, were it a GET's, is [length] bytes: the head it would have for GET, `Content-Length`
 * included when it has none (RFC 9110 section 9.3.2). Call [Lengthened.release] once the head was written.
 */
@InternalHttpApi
public fun headWithLength(
    head: ResponseHead,
    length: Long,
    memory: BufferFactory,
): Lengthened {
    if (head.fields.first(FieldNames.ContentLength, { true }, { false })) return Lengthened.AsGiven(head)
    val copy = FieldList(memory)
    for (i in 0 until head.fields.size) copy.addBinary(head.fields.name(i), head.fields.value(i))
    copy.add(FieldNames.ContentLength, length.toString())
    return Lengthened.Added(ResponseHead(head.status, head.version, copy), copy)
}

/** A head of an answer to HEAD with its length: the caller's own, or a copy with the length added (whose memory is [release]d). */
@InternalHttpApi
public sealed interface Lengthened {
    public val head: ResponseHead

    /** Gives back what the head made, if anything. */
    public fun release()

    /** The head already declared a length. */
    public class AsGiven(
        override val head: ResponseHead,
    ) : Lengthened {
        override fun release(): Unit = Unit
    }

    /** A copy of the head with the length added. */
    public class Added(
        override val head: ResponseHead,
        private val fields: FieldList,
    ) : Lengthened {
        override fun release(): Unit = fields.release()
    }
}

/**
 * The sends of a response whose content is clipped ([ContentClip.Drop] or [ContentClip.Refuse]): a send never reaches [inner]. Dropped
 * bytes are taken (the buffer is read to its limit) and the send is `Unit`; refused bytes are left and the send is the [LengthMismatch].
 * Everything that only builds or encodes is [inner]'s, so memory is the connection's.
 */
@InternalHttpApi
@InternalIoApi
public class ClippedSends(
    private val inner: ScopedSends,
    private val clip: ContentClip,
) : ScopedSends() {
    override val memory: BufferFactory get() = inner.memory

    override fun chain(): ChainedWriteBuffer = inner.chain()

    override fun chainDone(): Unit = inner.chainDone()

    override fun turnDue(): Boolean = inner.turnDue()

    override suspend fun giveTurn(): Unit = inner.giveTurn()

    override fun sendNow(
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any {
        if (!bytes.hasRemaining()) return Unit
        return when (clip) {
            ContentClip.Drop -> {
                bytes.position(bytes.limit())
                Unit
            }
            else -> noContentFor(bytes.remaining().toLong())
        }
    }

    override fun sendRunNow(
        segments: ByteSegments,
        run: Int,
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any = sendNow(bytes, policy)

    override fun sendRunsNow(
        segments: ByteSegments,
        policy: Deadline,
    ): Any = if (clip === ContentClip.Drop) Unit else noContentFor(segments.size.inWholeBytes)

    override suspend fun sendRunsWaiting(
        now: Any,
        segments: ByteSegments,
        policy: Deadline,
    ): Any = sendRunsNow(segments, policy)

    override suspend fun sendWaiting(
        now: Any,
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any = sendNow(bytes, policy)

    override fun <T> valueNow(
        value: T,
        encoder: Encoder<T>,
    ): Any = inner.valueNow(value, encoder)

    override suspend fun <T> valueWaiting(
        value: T,
        encoder: Encoder<T>,
        policy: Deadline,
    ): Any = if (clip === ContentClip.Drop) Unit else noContentFor(0L) // bound not used: nothing waits

    override fun sendDone(bytes: PlatformBuffer): Unit = inner.sendDone(bytes)

    override fun close(): Unit = inner.close()
}
