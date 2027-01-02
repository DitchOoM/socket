@file:MustUseReturnValues

package com.ditchoom.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8Check
import com.ditchoom.buffer.Utf8Checked
import com.ditchoom.buffer.readText
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TextRefused

/**
 * The text a standard's close frame carries: what the text types of QUIC and of WebTransport are built on, each with its own limit and its own
 * type (build one for another standard's text field the same way): whole UTF-8, at most [size] of [most] bytes, made from a String or from bytes in a buffer (a view: nothing of them is copied).
 */
class CloseTextBody private constructor(
    private val held: Held,
    /** The UTF-8 bytes it is. */
    val size: Int,
) {
    /** What the text is held as: a String, or bytes lent in a buffer with the proof that they were checked. */
    private sealed interface Held {
        class Characters(
            val string: String,
        ) : Held

        class Bytes(
            val view: ReadBuffer,
            val proof: Utf8Checked,
        ) : Held
    }

    /** The text as a String. Of a view it is one decode. */
    fun text(): String =
        when (val now = held) {
            is Held.Characters -> now.string
            is Held.Bytes -> {
                val at = now.view.position()
                try {
                    now.view.readText(now.proof)
                } finally {
                    now.view.position(at)
                }
            }
        }

    companion object {
        /** [text] when it is non-empty, well-formed and at most [most] bytes of UTF-8. */
        fun of(
            text: String,
            most: Int,
        ): Outcome<CloseTextBody, TextRefused> {
            if (text.isEmpty()) return Outcome.failed(TextRefused.Empty)
            var bytes = 0
            var at = 0
            while (at < text.length) {
                val char = text[at]
                when {
                    char.isHighSurrogate() && at + 1 < text.length && text[at + 1].isLowSurrogate() -> {
                        bytes += 4
                        at += 2
                        continue
                    }
                    char.isSurrogate() -> return Outcome.failed(TextRefused.Malformed(at))
                    char.code < 0x80 -> bytes += 1
                    char.code < 0x800 -> bytes += 2
                    else -> bytes += 3
                }
                at++
            }
            if (bytes > most) return Outcome.failed(TextRefused.TooLong(bytes, most))
            return Outcome.ok(CloseTextBody(Held.Characters(text), bytes))
        }

        /** The bytes of [bytes] (position to limit; nothing moves, nothing is copied) when non-empty, well-formed UTF-8 and at most [most]. */
        fun of(
            bytes: ReadBuffer,
            most: Int,
        ): Outcome<CloseTextBody, TextRefused> {
            val size = bytes.remaining()
            if (size == 0) return Outcome.failed(TextRefused.Empty)
            if (size > most) return Outcome.failed(TextRefused.TooLong(size, most))
            return when (val made = Utf8Checked.of(bytes, bytes.position(), size)) {
                is Utf8Check.Valid -> Outcome.ok(CloseTextBody(Held.Bytes(bytes, made.proof), size))
                is Utf8Check.Malformed -> Outcome.failed(TextRefused.Malformed(made.at))
                is Utf8Check.Incomplete -> Outcome.failed(TextRefused.Malformed(made.at))
            }
        }

        /** The longest front of [message] that fits [most] bytes and ends between two characters, on purpose. */
        fun cut(
            message: String,
            most: Int,
        ): Outcome<CloseTextBody, TextRefused> = of(message.utf8Front(most), most)
    }
}
