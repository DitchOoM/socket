@file:MustUseReturnValues

package com.ditchoom.quic

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.CloseTextBody
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TextRefused

/**
 * The text of a QUIC CONNECTION_CLOSE frame (its reason phrase, RFC 9000 section 19.19), which the standard has for people: the code is what
 * decides, and nothing of ours decides on a text. At most [MOST_BYTES] of UTF-8, a limit of ours (the standard has none but one packet), and
 * non-empty: to send no text, call the close that takes none. A text over the limit is refused before anything closes; cut it on purpose with [cut].
 *
 * ```kotlin given="connection: QuicConnection, utf8: ReadBuffer"
 * val text = QuicCloseText.of("more than 100 a second").orReturn { return Outcome.failed(it) }
 * connection.close(ChatClose.TooManyMessages, text)
 *
 * // UTF-8 already in a buffer: checked in place, not copied
 * val same = QuicCloseText.of(utf8).orReturn { return Outcome.failed(it) }
 * ```
 */
class QuicCloseText private constructor(
    private val body: CloseTextBody,
) {
    /** The UTF-8 bytes of the text. */
    val size: Int get() = body.size

    /** The text as a String (for a log). Of a text made from a buffer it is one decode. */
    fun text(): String = body.text()

    override fun toString(): String = "QuicCloseText($size bytes)"

    companion object {
        /** The most bytes of UTF-8 a close's text has. */
        const val MOST_BYTES: Int = 512

        /** [text] as a close's text: [TextRefused.Empty] for none, [TextRefused.Malformed] for half a character, [TextRefused.TooLong] above [MOST_BYTES]. */
        fun of(text: String): Outcome<QuicCloseText, TextRefused> = wrap(CloseTextBody.of(text, MOST_BYTES))

        /**
         * The UTF-8 in [utf8] (position to limit) as a close's text, checked where it lies: nothing moves and nothing is copied. The bytes are lent
         * until the close that takes the text has returned.
         */
        fun of(utf8: ReadBuffer): Outcome<QuicCloseText, TextRefused> = wrap(CloseTextBody.of(utf8, MOST_BYTES))

        /** The longest front of [message] that fits [MOST_BYTES], cut on purpose, and between two characters. */
        fun cut(message: String): Outcome<QuicCloseText, TextRefused> = wrap(CloseTextBody.cut(message, MOST_BYTES))

        private fun wrap(made: Outcome<CloseTextBody, TextRefused>): Outcome<QuicCloseText, TextRefused> =
            made.fold({ Outcome.ok(QuicCloseText(it)) }, { Outcome.failed(it) })
    }
}
