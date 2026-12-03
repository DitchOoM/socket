package com.ditchoom.socket.http3.codec

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.stream.StreamProcessor
import kotlin.jvm.JvmInline
import kotlin.time.Duration

/** A stream whose bytes are parsed where they lie: each lend is the stream's own buffer, held until given back. */
internal interface LendingSource {
    /**
     * The stream's next bytes once it has [atLeast] of them in one piece, those given back unread first; or the end
     * that says it never will, with what was given back kept. The bytes are held until [giveBack].
     */
    suspend fun lend(
        atLeast: LendAtLeast,
        timeout: Duration,
    ): Lend

    /** Gives lent [bytes] back; what is left after their position is the start of the next lend. */
    fun giveBack(bytes: ReadBuffer)

    /** A buffer of [size] bytes the reader owns, for a frame larger than a lend holds. */
    fun allocate(size: Int): PlatformBuffer

    /** The stream is read no more. */
    fun letGo()
}

/**
 * How many bytes a [LendingSource.lend] waits to have in one piece: from one to [MAX_BYTES], so a stream can always
 * hold them. A frame larger than [MAX_BYTES] is taken in parts.
 */
@JvmInline
internal value class LendAtLeast private constructor(
    val bytes: Int,
) {
    override fun toString(): String = "LendAtLeast($bytes)"

    companion object {
        /** The most bytes a lend can wait to have in one piece. */
        const val MAX_BYTES: Int = 16_384

        /** Whatever the stream has. */
        val Any: LendAtLeast = LendAtLeast(1)

        /** [bytes] of them, held to one at least and [MAX_BYTES] at most. */
        fun of(bytes: Int): LendAtLeast = LendAtLeast(bytes.coerceIn(1, MAX_BYTES))

        /** One byte more than the [left] a parser left unread, so the next lend brings bytes it was not shown. */
        fun moreThan(left: Int): LendAtLeast = of(left.coerceAtMost(MAX_BYTES - 1) + 1)
    }
}

/** The application code of a peer's RESET_STREAM as a read met it. */
sealed interface PeerResetCode {
    /** The reset carried [code], the peer's application error code. */
    data class Carried(
        val code: Long,
    ) : PeerResetCode

    /** The reset came over a byte stream whose reset result has no code to carry. */
    data object Uncarried : PeerResetCode
}

/** What a [LendingSource.lend] came to. */
internal sealed interface Lend {
    /** [bytes], the stream's own, lent until given back. */
    class Bytes(
        override val bytes: ReadBuffer,
    ) : Lend,
        Held.Holding

    /** The stream will never have the bytes asked for. */
    sealed interface Ended : Lend

    /** The peer finished the stream. */
    data object Finished : Ended

    /** The peer reset the stream, with [peer] as its code. */
    data class Reset(
        val peer: PeerResetCode,
    ) : Ended

    /** The connection ended before the peer finished the stream; [failure] is what a read past its bytes throws. */
    class ConnectionGone(
        val failure: Exception,
    ) : Ended
}

/**
 * A [ByteStream] lent from as a [LendingSource]: chunks are appended to [processor], and a lend is a view of all it
 * holds, joined into one buffer when they span chunks. Bytes given back stay in [processor].
 */
internal class ProcessorSource(
    private val stream: ByteStream,
    private val processor: StreamProcessor,
    private val buffers: BufferFactory,
) : LendingSource {
    override suspend fun lend(
        atLeast: LendAtLeast,
        timeout: Duration,
    ): Lend {
        while (true) {
            if (processor.available() >= atLeast.bytes) {
                val view = processor.peekBuffer(0, processor.available())
                if (view != null) return Lend.Bytes(view)
            }
            when (val read = stream.read(timeout)) {
                is ReadResult.Data -> processor.append(read.buffer)
                ReadResult.End -> return Lend.Finished
                // A buffer-flow [ReadResult.Reset] carries no code, so this source cannot know it.
                ReadResult.Reset -> return Lend.Reset(PeerResetCode.Uncarried)
            }
        }
    }

    override fun giveBack(bytes: ReadBuffer) {
        val taken = bytes.position()
        bytes.freeIfNeeded()
        processor.skip(taken)
    }

    override fun allocate(size: Int): PlatformBuffer = buffers.allocate(size)

    override fun letGo() = processor.release()
}
