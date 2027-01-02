@file:MustUseReturnValues

package com.ditchoom.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.CloseTextBody
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TextRefused

/**
 * The text of a WebTransport session close (CLOSE_WEBTRANSPORT_SESSION, its message; draft-ietf-webtrans-http3 section 6), which the standard has for people: the code is what
 * decides, and nothing of ours decides on a text. At most [MOST_BYTES] of UTF-8, the draft's own, and
 * non-empty: to send no text, call the close that takes none. A text over the limit is refused before anything closes; cut it on purpose with [cut].
 *
 * ```kotlin given="session: WebTransportSession, utf8: ReadBuffer"
 * val text = WebTransportCloseText.of("more than 100 a second").orReturn { return Outcome.failed(it) }
 * session.close(ChatClose.TooManyMessages, text)
 *
 * // UTF-8 already in a buffer: checked in place, not copied
 * val same = WebTransportCloseText.of(utf8).orReturn { return Outcome.failed(it) }
 * ```
 */
@ExperimentalIoApi
class WebTransportCloseText private constructor(
    private val body: CloseTextBody,
) {
    /** The UTF-8 bytes of the text. */
    val size: Int get() = body.size

    /** The text as a String (for a log). Of a text made from a buffer it is one decode. */
    fun text(): String = body.text()

    override fun toString(): String = "WebTransportCloseText($size bytes)"

    companion object {
        /** The most bytes of UTF-8 a close's text has. */
        const val MOST_BYTES: Int = 1024

        /** [text] as a close's text: [TextRefused.Empty] for none, [TextRefused.Malformed] for half a character, [TextRefused.TooLong] above [MOST_BYTES]. */
        fun of(text: String): Outcome<WebTransportCloseText, TextRefused> = wrap(CloseTextBody.of(text, MOST_BYTES))

        /**
         * The UTF-8 in [utf8] (position to limit) as a close's text, checked where it lies: nothing moves and nothing is copied. The bytes are lent
         * until the close that takes the text has returned.
         */
        fun of(utf8: ReadBuffer): Outcome<WebTransportCloseText, TextRefused> = wrap(CloseTextBody.of(utf8, MOST_BYTES))

        /** The longest front of [message] that fits [MOST_BYTES], cut on purpose, and between two characters. */
        fun cut(message: String): Outcome<WebTransportCloseText, TextRefused> = wrap(CloseTextBody.cut(message, MOST_BYTES))

        private fun wrap(made: Outcome<CloseTextBody, TextRefused>): Outcome<WebTransportCloseText, TextRefused> =
            made.fold({ Outcome.ok(WebTransportCloseText(it)) }, { Outcome.failed(it) })
    }
}
