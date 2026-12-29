package com.ditchoom.io

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.HeldChunk
import com.ditchoom.io.chunk.Staging

/**
 * The reads of a link on their way to a receiver that goes on where they stopped. Only [ChunkedReads.handOver] makes one, and what puts a
 * receiver in asks for one: a receiver cannot be put in by code that did not ask the reads what they hold. Valid inside that call only.
 */
@InternalIoApi
class ReadsGiven internal constructor(
    private val held: HeldChunk,
) {
    /** The bytes the reads took from the link and no block used: the receiver's from now on, before anything the link still has. */
    fun take(): HeldOver = held.takeOut()

    /** The receiver was not put in: the reads hold [what] they gave again. */
    fun putBack(what: HeldOver) = held.putBack(what)
}

/** What a link's reads held when a receiver took their place. */
@InternalIoApi
sealed interface HeldOver {
    data object Nothing : HeldOver

    /** [bytes], not empty, in the memory they were read into. */
    sealed class Bytes(
        val bytes: ReadBuffer,
    ) : HeldOver {
        /** The receiver is done with them. Once; any thread. */
        abstract fun giveBack()
    }
}

/** The link's own buffer. */
internal class LinkBytes(
    bytes: ReadBuffer,
    private val source: ChunkReads,
) : HeldOver.Bytes(bytes) {
    override fun giveBack() = source.giveBack(bytes)
}

/** Several buffers of the link, joined by the reads. */
internal class JoinedBytes(
    val buffer: PlatformBuffer,
    private val staging: Staging,
) : HeldOver.Bytes(buffer) {
    override fun giveBack() = staging.giveBack(buffer)
}
