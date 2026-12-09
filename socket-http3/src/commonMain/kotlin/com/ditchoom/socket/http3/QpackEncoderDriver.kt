package com.ditchoom.socket.http3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.h3.Http3StreamId
import com.ditchoom.http.h3.InsertCount
import com.ditchoom.http.h3.QpackDecoderInstruction
import com.ditchoom.http.h3.QpackEncodedSection
import com.ditchoom.http.h3.QpackEncoder
import com.ditchoom.http.h3.QpackEncoderInstruction
import com.ditchoom.http.h3.QpackHeaderField
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A connection's [QpackEncoder], for the many coroutines that encode on it. [send] puts one instruction on our QPACK
 * encoder stream: all of it, or it throws and none.
 *
 * One lock, held from a section's encoding until its instructions are sent: they leave in the order they changed the
 * table, and before the section that references them is given to its caller. An instruction not sent, because [send]
 * failed or its request was cancelled, is sent before anything else is encoded.
 */
internal class QpackEncoderDriver(
    peerMaxCapacity: Long,
    peerMaxBlockedStreams: Long = 0,
    private val send: suspend (QpackEncoderInstruction) -> Unit,
) {
    private val encoder = QpackEncoder(peerMaxCapacity, peerMaxBlockedStreams)
    private val mutex = Mutex()

    /** [QpackEncoder.insertCount], for tests. */
    val insertCountValue: InsertCount get() = encoder.insertCount

    /** [QpackEncoder.outstandingStreams], for tests. */
    fun outstandingStreams(): Int = encoder.outstandingStreams

    /** [QpackEncoder.setCapacity], sent. */
    suspend fun setCapacity(capacity: Long) =
        mutex.withLock {
            encoder.setCapacity(capacity)
            encoder.sendInstructions { send(it) }
        }

    /** Encodes [fields] for [streamId], its instructions sent: the payload of a HEADERS frame, the caller's to free. */
    suspend fun encodeSection(
        fields: List<QpackHeaderField>,
        streamId: Http3StreamId,
        pool: BufferPool,
    ): ReadBuffer =
        mutex.withLock {
            encoder.sendInstructions { send(it) }
            val section = encoder.encodeSection(fields, streamId, pool)
            sendInstructionsOf(section)
            section.payload
        }

    private suspend inline fun sendInstructionsOf(section: QpackEncodedSection) =
        try {
            encoder.sendInstructions { send(it) }
        } catch (e: Throwable) {
            encoder.abandon(section)
            throw e
        }

    /** [QpackEncoder.receive]. */
    suspend fun processDecoderInstruction(instruction: QpackDecoderInstruction) = mutex.withLock { encoder.receive(instruction) }
}
