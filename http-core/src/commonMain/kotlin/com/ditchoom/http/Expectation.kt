package com.ditchoom.http

import com.ditchoom.sansio.FieldName

/**
 * What a request's `Expect` field asks of the server (RFC 9110 section 10.1.1), the same for every HTTP version.
 *
 * - [Absent]: nothing is expected (also: `100-continue` in an HTTP/1.0 request, which a server must ignore).
 * - [Continue]: `100-continue`. The server sends `100 Continue` when it first wants the request's content, never when it answers without
 *   reading it, and never after a final head.
 * - [Unknown]: some other expectation, or one among others. The server answers `417 Expectation Failed` (section 10.1.1) and does not
 *   run the request.
 */
@InternalHttpApi
public sealed interface Expectation {
    public data object Absent : Expectation

    public data object Continue : Expectation

    public data object Unknown : Expectation

    public companion object {
        /** Classifies [head]'s `Expect` field(s); allocates nothing when there is none. */
        public fun of(head: RequestHead): Expectation {
            val fields = head.fields
            var found = false
            var plain = true
            for (i in 0 until fields.size) {
                if (!fields.nameIs(i, ExpectName)) continue
                found = true
                val value = fields.value(i)
                val from = value.position()
                val scan =
                    forEachListElement(value, from, value.limit()) { start, end ->
                        if (!isContinue(value, start, end)) plain = false
                    }
                if (scan == Scan.Malformed) plain = false
            }
            return when {
                !found -> Absent
                !plain -> Unknown
                head.version == HttpVersion.Http10 -> Absent
                else -> Continue
            }
        }

        private val ExpectName = FieldName("expect")
        private const val TOKEN = "100-continue"

        // RFC 9110 section 10.1.1: the expectation token is compared without case.
        private fun isContinue(
            buffer: com.ditchoom.buffer.ReadBuffer,
            start: Int,
            end: Int,
        ): Boolean {
            if (end - start != TOKEN.length) return false
            for (k in TOKEN.indices) {
                val c = buffer[start + k].toInt() and 0xFF
                val lower = if (c in 'A'.code..'Z'.code) c + 32 else c
                if (lower != TOKEN[k].code) return false
            }
            return true
        }
    }
}
