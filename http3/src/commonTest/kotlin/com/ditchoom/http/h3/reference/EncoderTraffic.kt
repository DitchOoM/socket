package com.ditchoom.http.h3.reference

import com.ditchoom.http.h3.Http3StreamId
import com.ditchoom.http.h3.InsertCountDelta
import com.ditchoom.http.h3.QpackDecoderInstruction
import com.ditchoom.http.h3.QpackHeaderField

/** What a connection asks of its QPACK encoder, one seed's worth. */
internal sealed interface EncoderStep {
    data class Encode(
        val streamId: Http3StreamId,
        val fields: List<QpackHeaderField>,
    ) : EncoderStep

    data class Capacity(
        val capacity: Long,
    ) : EncoderStep

    /** Accepted or refused, as it happens to fit what the encoder has sent. */
    data class Receive(
        val instruction: QpackDecoderInstruction,
    ) : EncoderStep
}

internal class EncoderTraffic(
    seed: Int,
) {
    private val traffic = QpackTraffic(seed)
    private val random = traffic.random
    private val unacknowledged = mutableListOf<Http3StreamId>()
    val maxCapacity = longArrayOf(0, 64, 256, 400, 512, 700, 1024, 4096)[random.nextInt(8)]
    val maxBlocked = longArrayOf(0, 1, 3, 100)[random.nextInt(4)]

    /** Step [i]. */
    fun step(i: Int): EncoderStep {
        if (i == 0) return EncoderStep.Capacity(maxCapacity)
        return when (random.nextInt(20)) {
            in 0..10 -> EncoderStep.Encode(Http3StreamId(4L * random.nextInt(12)), traffic.fields())
            in 11..14 -> EncoderStep.Receive(QpackDecoderInstruction.SectionAck(someStream(remove = true)))
            15 -> EncoderStep.Receive(QpackDecoderInstruction.StreamCancellation(someStream(remove = false)))
            in 16..18 -> EncoderStep.Receive(QpackDecoderInstruction.InsertCountIncrement(InsertCountDelta(random.nextLong(0, 4))))
            else -> EncoderStep.Capacity(random.nextLong(0, maxCapacity + 10))
        }
    }

    fun referenced(streamId: Http3StreamId) {
        unacknowledged += streamId
    }

    private fun someStream(remove: Boolean): Http3StreamId {
        if (unacknowledged.isEmpty()) return Http3StreamId(4L * random.nextInt(12))
        val at = random.nextInt(unacknowledged.size)
        return if (remove) unacknowledged.removeAt(at) else unacknowledged[at]
    }

    companion object {
        const val SEEDS = 400
        const val STEPS = 60
    }
}
