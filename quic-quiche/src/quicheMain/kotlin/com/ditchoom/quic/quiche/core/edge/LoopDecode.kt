package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.io.decode.FrameLook
import com.ditchoom.io.decode.decodedAs
import com.ditchoom.io.loop.CallerSide
import com.ditchoom.quic.QuicFrameFailure

/** What the loop did for a receive's parked read: nothing, decoded the frame at the buffer's start, or found it unreadable. */
internal enum class LoopAnswer { None, Decoded, Broke }

/** A stream's ask: none yet (no receive has parked on it), or the [FrameAsk] its first receive made. */
internal sealed interface AskHold

/** No receive has parked on this stream. */
internal object NoAsk : AskHold

/** The one [FrameAsk] of a stream, made by its first receive. */
internal class Asking(
    val ask: FrameAsk,
) : AskHold

/**
 * What a parked read asks of the loop, fixed when the read parks and carried by the read ([ReadHold.Waiting.question]): the
 * loop decodes with what the read it looked at asked and nothing else, so a read cancelled and replaced while the loop looked
 * cannot lend its frame to, or decode with the decoder of, the read after it.
 */
internal sealed interface Question

/** A plain read: the loop decodes nothing for it. */
internal data object NoQuestion : Question

/**
 * A receive's read: the loop may decode the frame at the start of the bytes it reads for it, with [decoder], when [framing]
 * finds it whole within [bound]. Immutable, and shared by the reads of one stream that ask the same, so a receive allocates none.
 * The loop's answer is published to [ask] only when the read that asked takes it ([FrameAsk.decoded]).
 */
internal class FrameQuestion(
    val ask: FrameAsk,
    val decoder: Decoder<*>,
    val framing: FrameDetector,
    val bound: Int,
) : Question

/**
 * The loop's answer to the read that asked [this]: published after the move that lent that read its bytes, by the move that won.
 * [value] is the frame it decoded, [failure] why it could not.
 */
internal fun Question.published(
    answer: LoopAnswer,
    value: Any,
    failure: QuicFrameFailure,
) {
    when (this) {
        is FrameQuestion ->
            when (answer) {
                LoopAnswer.None -> Unit
                LoopAnswer.Decoded -> ask.decoded(value)
                LoopAnswer.Broke -> ask.broke(failure)
            }
        is NoQuestion -> Unit
    }
}

/**
 * A stream's receive answers: the loop publishes into it, after the answer to the read that asked has moved that read off the
 * hold, and the reader reads it once that read resumed (the move and the resume order the two). One reader at a time, and
 * one ask a stream, made by its first receive; a receive allocates nothing here when it asks what the one before asked.
 */
@CallerSide
internal class FrameAsk {
    /** Loop only: the scratch the loop looks at a frame with. */
    val look = FrameLook()

    var answer = LoopAnswer.None
        private set
    private var value: Any = Unit
    private var failure: QuicFrameFailure = QuicFrameFailure.Unframed
    private var question: Question = NoQuestion

    /** The reader's, before its read parks: what the loop may do for it, and no answer yet. */
    fun ask(
        decoder: Decoder<*>,
        framing: FrameDetector,
        bound: Int,
    ): FrameQuestion {
        answer = LoopAnswer.None
        value = Unit
        failure = QuicFrameFailure.Unframed
        when (val last = question) {
            is FrameQuestion -> if (last.decoder === decoder && last.framing === framing && last.bound == bound) return last
            is NoQuestion -> Unit
        }
        return FrameQuestion(this, decoder, framing, bound).also { question = it }
    }

    /** The loop's, once the read this was decoded for is answered: [value] is its frame. */
    fun decoded(value: Any) {
        this.value = value
        answer = LoopAnswer.Decoded
    }

    /** The loop's, once the read this was decoded for is answered: [failure] is why its frame cannot be read. */
    fun broke(failure: QuicFrameFailure) {
        this.failure = failure
        answer = LoopAnswer.Broke
    }

    /** The reader's: the value the loop decoded with [by], handed over once. */
    fun <T> takeValue(by: Decoder<T>): T {
        val taken = value
        value = Unit
        answer = LoopAnswer.None
        return by.decodedAs(taken)
    }

    /** The reader's: why the loop could not decode the frame, handed over once. */
    fun takeFailure(): QuicFrameFailure {
        val taken = failure
        failure = QuicFrameFailure.Unframed
        answer = LoopAnswer.None
        return taken
    }
}
