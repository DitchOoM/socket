@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.pool.BufferPool
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A connection's [QpackEncoder], for the many coroutines that encode on it. [send] puts one instruction on our QPACK
 * encoder stream: all of it, or it throws and none.
 *
 * One lock, held from a section's encoding until its instructions are sent: they leave in the order they changed the
 * table, and before the section that references them is given to its caller. An instruction not sent, because [send]
 * failed or its request was cancelled, is sent before anything else is encoded.
 *
 * A section given up unsent, or on a stream that ended before QUIC had a byte of it, lets go of its entries at once, or, while another has
 * the lock, before the next section is encoded. [remembersNoMore] is told once, when a section first goes without the dynamic table because
 * the peer let go of none of [QpackEncoder.MAX_OUTSTANDING_SECTIONS].
 */
internal class QpackEncoderDriver(
    peerMaxCapacity: ByteCount,
    peerMaxBlockedStreams: Long = 0,
    private val remembersNoMore: (sections: Int) -> Unit = {},
    private val send: suspend (QpackEncoderInstruction) -> Unit,
) : SectionsEncoder {
    private val encoder = QpackEncoder(peerMaxCapacity, peerMaxBlockedStreams)
    private val mutex = Mutex()

    // What ended while another had the lock, which may wait for the peer's credit. Nothing is encoded meanwhile, so it is at most what was encoded
    // before: a few a stream open then.
    private val ended = Channel<Ended>(Channel.UNLIMITED)

    // The streams that were over meanwhile, which may be any number: as many as the encoder has notes, the newest. A note that stays does no harm.
    private val over = Channel<Http3StreamId>(QpackEncoder.MAX_CANCELLED_NOTED, BufferOverflow.DROP_OLDEST)

    private sealed interface Ended {
        /** Given up unsent. */
        class Section(
            val section: QpackEncodedSection,
        ) : Ended

        /** Over with nothing of it handed to QUIC. */
        class NeverReached(
            val stream: Http3StreamId,
        ) : Ended
    }

    // How many cancelled streams the encoder has a note of, as of the last call under the lock: with none, a stream that is over costs one read.
    @Volatile
    private var noted = 0

    private val told = AtomicInt(NOT_TOLD)

    /** [QpackEncoder.insertCount], for tests. */
    val insertCountValue: InsertCount get() = encoder.insertCount

    /** [QpackEncoder.outstandingStreams], for tests. */
    fun outstandingStreams(): Int = encoder.outstandingStreams

    /** [QpackEncoder.cancelledStreams], for tests. */
    fun cancelledStreams(): Int = encoder.cancelledStreams

    /** [QpackEncoder.setCapacity], sent. */
    suspend fun setCapacity(capacity: ByteCount) =
        mutex.withLock {
            encoder.setCapacity(capacity)
            encoder.sendInstructions { send(it) }
        }

    /** Encodes [fields] for [streamId], its instructions sent: the caller's to send or to release. */
    suspend fun encodeSection(
        fields: List<QpackHeaderField>,
        streamId: Http3StreamId,
        pool: BufferPool,
    ): SectionToSend =
        mutex.withLock {
            letGoEnded()
            encoder.sendInstructions { send(it) }
            if (encoder.remembersNoMore && told.compareAndSet(NOT_TOLD, TOLD)) remembersNoMore(QpackEncoder.MAX_OUTSTANDING_SECTIONS)
            val section = encoder.encodeSection(fields, streamId, pool)
            sendInstructionsOf(section)
            Encoded(section)
        }

    private inner class Encoded(
        private val section: QpackEncodedSection,
    ) : SectionToSend(section.payload) {
        override val rememberedBy: SectionsEncoder get() = this@QpackEncoderDriver

        override fun neverSent() {
            if (section.referencesTable) ends(Ended.Section(section))
        }
    }

    override fun neverReached(stream: Http3StreamId) = ends(Ended.NeverReached(stream))

    override fun streamOver(stream: Http3StreamId) {
        if (noted == 0) return
        over.trySend(stream)
        letGoIfNobodyEncodes()
    }

    private fun ends(what: Ended) {
        ended.trySend(what)
        letGoIfNobodyEncodes()
    }

    private fun letGoIfNobodyEncodes() {
        if (!mutex.tryLock()) return
        try {
            letGoEnded()
        } finally {
            mutex.unlock()
        }
    }

    private fun letGoEnded() {
        while (true) {
            when (val what = ended.tryReceive().getOrNull() ?: break) {
                is Ended.Section -> encoder.letGo(what.section)
                is Ended.NeverReached -> encoder.letGoOf(what.stream)
            }
        }
        while (true) {
            encoder.streamOver(over.tryReceive().getOrNull() ?: return)
            noted = encoder.cancelledStreams
        }
    }

    private suspend inline fun sendInstructionsOf(section: QpackEncodedSection) =
        try {
            encoder.sendInstructions { send(it) }
        } catch (e: Throwable) {
            encoder.abandon(section)
            throw e
        }

    /** [QpackEncoder.receive]. */
    suspend fun processDecoderInstruction(instruction: QpackDecoderInstruction) =
        mutex.withLock {
            encoder.receive(instruction)
            noted = encoder.cancelledStreams
        }

    private companion object {
        const val NOT_TOLD = 0
        const val TOLD = 1
    }
}
