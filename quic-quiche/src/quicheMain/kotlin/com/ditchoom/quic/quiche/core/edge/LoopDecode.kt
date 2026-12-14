package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.io.decode.FrameLook
import com.ditchoom.quic.QuicFrameFailure

/** What the loop did for a receive's parked read: nothing, decoded the frame at the buffer's start, or found it unreadable. */
internal enum class LoopAnswer { None, Decoded, Broke }

/**
 * A stream's receive, as the loop may serve it while the read is parked: the reader [arm]s it before it parks and lets
 * go of it ([disarm]) when the read came back; the loop reads it only while it is armed, and the reader reads its answer
 * once the read resumed. One reader at a time, so the fields are plain: the park and the resume order them. One object a
 * stream, made by its first receive; nothing is made per frame.
 */
internal class FrameAsk {
    var armed = false
        private set
    private var decoder: Decoder<*>? = null
    private var framing: FrameDetector? = null
    private var bound = 0
    private val look = FrameLook()

    var answer = LoopAnswer.None
        private set
    private var value: Any? = null
    private var failure: QuicFrameFailure? = null

    fun arm(
        decoder: Decoder<*>,
        framing: FrameDetector,
        bound: Int,
    ) {
        this.decoder = decoder
        this.framing = framing
        this.bound = bound
        answer = LoopAnswer.None
        armed = true
    }

    fun disarm() {
        armed = false
        decoder = null
        framing = null
    }

    fun decoder(): Decoder<*> = decoder ?: error("a receive that is not armed has no decoder")

    /** The frame at the start of [bytes] when all of it is held and within the bound: its length, else `-1`. */
    fun wholeFrameBytes(bytes: ReadBuffer): Int {
        val framing = framing ?: return -1
        return look.wholeBytes(bytes, framing, bound)
    }

    fun decoded(value: Any?) {
        this.value = value
        answer = LoopAnswer.Decoded
    }

    fun broke(failure: QuicFrameFailure) {
        this.failure = failure
        answer = LoopAnswer.Broke
    }

    /** The reader's: the value the loop decoded, handed over once. */
    @Suppress("UNCHECKED_CAST")
    fun <T> takeValue(): T {
        val taken = value as T
        value = null
        answer = LoopAnswer.None
        return taken
    }

    /** The reader's: why the loop could not decode the frame, handed over once. */
    fun takeFailure(): QuicFrameFailure {
        val taken = failure ?: error("a broke answer has its failure")
        failure = null
        answer = LoopAnswer.None
        return taken
    }

}
