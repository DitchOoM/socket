package com.ditchoom.socket.http3.codec

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.socket.quic.ReadAtLeast
import kotlin.time.Duration

/** A stream whose bytes are parsed where they lie: each lend is the stream's own buffer, held until given back. */
internal interface LendingSource {
    /**
     * The stream's next bytes once it has [atLeast] of them in one piece, those given back unread first; or the end
     * that says it never will, with what was given back kept. The bytes are held until [giveBack].
     */
    suspend fun lend(
        atLeast: ReadAtLeast,
        timeout: Duration,
    ): Lend

    /** Gives lent [bytes] back; what is left after their position is the start of the next lend. */
    fun giveBack(bytes: ReadBuffer)

    /** A buffer of [size] bytes the reader owns, for a frame larger than a lend holds. */
    fun allocate(size: Int): PlatformBuffer

    /** The stream is read no more. */
    fun letGo()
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

    /** The peer reset the stream. */
    data object Reset : Ended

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
        atLeast: ReadAtLeast,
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
                ReadResult.Reset -> return Lend.Reset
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
