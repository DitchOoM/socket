package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.io.decode.FrameLook
import com.ditchoom.io.decode.decodedAs
import com.ditchoom.io.loop.CallerSide
import com.ditchoom.quic.QuicFrameFailure

/** What the loop did for a receive's parked read: nothing, decoded the frame at the buffer's start, or found it unreadable. */
internal enum class LoopAnswer { None, Decoded, Broke }

/** Whether a receive is waiting for the loop's help: it is between [FrameAsk.arm] and [FrameAsk.disarm]. */
private enum class AskPhase { Disarmed, Armed }

/** A stream's ask: none yet (no receive has parked on it), or the [FrameAsk] its first receive made. */
internal sealed interface AskHold

/** No receive has parked on this stream. */
internal object NoAsk : AskHold

/** The one [FrameAsk] of a stream, made by its first receive. */
internal class Asking(
    val ask: FrameAsk,
) : AskHold

/**
 * A stream's receive, as the loop may serve it while the read is parked: the reader [arm]s it before it parks and lets
 * go of it ([disarm]) when the read came back; the loop reads it only while it is armed, and the reader reads its answer
 * once the read resumed. One reader at a time, so the fields are plain: the park and the resume order them. One object a
 * stream, made by its first receive; nothing is made per frame.
 */
@CallerSide
internal class FrameAsk(
    private var decoder: Decoder<*>,
    private var framing: FrameDetector,
    private var bound: Int,
) {
    private val look = FrameLook()
    private var phase = AskPhase.Armed

    var answer = LoopAnswer.None
        private set
    private var value: Any = Unit
    private var failure: QuicFrameFailure = QuicFrameFailure.Unframed

    /** Whether a read is parked that the loop may answer. */
    val armed: Boolean get() = phase == AskPhase.Armed

    fun arm(
        decoder: Decoder<*>,
        framing: FrameDetector,
        bound: Int,
    ) {
        this.decoder = decoder
        this.framing = framing
        this.bound = bound
        answer = LoopAnswer.None
        phase = AskPhase.Armed
    }

    fun disarm() {
        phase = AskPhase.Disarmed
    }

    fun decoder(): Decoder<*> = decoder

    /** The frame at the start of [bytes] when all of it is held and within the bound: its length, else a number under one. */
    fun wholeFrameBytes(bytes: ReadBuffer): Int = look.wholeBytes(bytes, framing, bound)

    fun decoded(value: Any) {
        this.value = value
        answer = LoopAnswer.Decoded
    }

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
