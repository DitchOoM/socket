package com.ditchoom.http.h3

import com.ditchoom.buffer.MalformedTextException
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.readText
import com.ditchoom.http.latin1Of
import com.ditchoom.outcome.Value
import com.ditchoom.quic.Interleaving
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.Urgency

/**
 * The Priority header field and the field value of a PRIORITY_UPDATE frame (RFC 9218 §5): a Structured Fields Dictionary
 * (RFC 8941 §3.2) of which two members mean something, `u` (urgency, an Integer 0..7, default 3) and `i` (incremental, a
 * Boolean, default false). Any other member is ignored (§4); a member of the wrong type or out of range is ignored too, so it
 * leaves its half of the priority at the default. A field that is not a Dictionary at all is [Parsed.Malformed], and a
 * receiver treats it as absent (RFC 8941 §4.2).
 */
internal object PriorityField {
    /** The header field's name. */
    const val NAME: String = "priority"

    /** What [parse] made of a field value. */
    sealed interface Parsed {
        /** The field is a Dictionary; [priority] is what its `u` and `i` members say, the default for what they do not. */
        @Value
        class Priority(
            val priority: StreamPriority,
        ) : Parsed

        /** The field is not a Structured Fields Dictionary: ignore it. */
        data object Malformed : Parsed
    }

    /**
     * The priority the values of every [NAME] field in [fields] say, joined as one Dictionary (RFC 8941 §4.2: repeated
     * fields are one list); [StreamPriority.Default] when there is none or the joined field is malformed.
     */
    fun of(fields: List<QpackHeaderField>): StreamPriority {
        var joined = ""
        var found = false
        for (i in fields.indices) {
            val field = fields[i]
            if (field.name != NAME) continue
            joined = if (found) "$joined, ${field.value}" else field.value
            found = true
        }
        if (!found) return StreamPriority.Default
        return when (val parsed = parse(joined)) {
            is Parsed.Priority -> parsed.priority
            Parsed.Malformed -> StreamPriority.Default
        }
    }

    /** [of] for the regular fields of a received section: a value is read as text only where the field is a Priority one. */
    fun of(fields: H3Fields): StreamPriority {
        var joined = ""
        var found = false
        for (i in 0 until fields.size) {
            if (fields.name(i).text != NAME) continue
            val value = fields.valueOctets(i) { octets, from, to -> latin1Of(octets, from, to) }
            joined = if (found) "$joined, $value" else value
            found = true
        }
        if (!found) return StreamPriority.Default
        return when (val parsed = parse(joined)) {
            is Parsed.Priority -> parsed.priority
            Parsed.Malformed -> StreamPriority.Default
        }
    }

    /**
     * The text of [priority] as a Priority field value, naming only what differs from the default (§4: a member that is
     * absent has its default): `u=1`, `i`, `u=5, i`, and the empty string for [StreamPriority.Default], which a sender omits.
     */
    fun serialize(priority: StreamPriority): String {
        val urgency = priority.urgency.level
        val urgent = urgency != Urgency.Default.level
        val incremental =
            when (priority.interleaving) {
                Interleaving.Incremental -> true
                Interleaving.WholeFirst -> false
            }
        return when {
            urgent && incremental -> "u=$urgency, i"
            urgent -> "u=$urgency"
            incremental -> "i"
            else -> ""
        }
    }

    /**
     * The priority a PRIORITY_UPDATE frame's [value] says: its bytes are the field's text, which must be ASCII. Text a
     * Dictionary parser cannot read, bytes included, is [Parsed.Malformed].
     */
    fun parse(value: ReadBuffer): Parsed =
        try {
            parse(value.readText(value.remaining(), Utf8.Strict))
        } catch (_: MalformedTextException) {
            Parsed.Malformed
        }

    /** [priority] in one `Int`: urgency in the high bits, then whether it is incremental. */
    fun pack(priority: StreamPriority): Int =
        priority.urgency.level * 2 +
            when (priority.interleaving) {
                Interleaving.Incremental -> 1
                Interleaving.WholeFirst -> 0
            }

    /** The priority [pack] made [packed] of. */
    fun unpack(packed: Int): StreamPriority =
        when (val made = Urgency.of(packed / 2)) {
            is Urgency.Made.Ok ->
                StreamPriority.Default
                    .withUrgency(made.urgency)
                    .withInterleaving(if (packed % 2 == 1) Interleaving.Incremental else Interleaving.WholeFirst)
            Urgency.Made.OutOfRange -> StreamPriority.Default
        }

    /** The priority [value] says, or [Parsed.Malformed]. */
    fun parse(value: String): Parsed {
        val scan = Scan(value)
        scan.skipSpaces()
        var urgency: Urgency = Urgency.Default
        var interleaving: Interleaving = Interleaving.WholeFirst
        while (!scan.done()) {
            val key = scan.key()
            if (key.isEmpty()) return Parsed.Malformed
            val member: Member
            if (scan.take('=')) {
                member = scan.item()
                if (member === Member.Invalid) return Parsed.Malformed
            } else {
                member = Member.On
                if (!scan.parameters()) return Parsed.Malformed
            }
            when (key) {
                "u" ->
                    urgency =
                        when (member) {
                            is Member.Whole ->
                                when (val made = Urgency.of(if (member.value in 0L..7L) member.value.toInt() else -1)) {
                                    is Urgency.Made.Ok -> made.urgency
                                    Urgency.Made.OutOfRange -> Urgency.Default
                                }
                            Member.On, Member.Off, Member.Other, Member.Invalid -> Urgency.Default
                        }
                "i" ->
                    interleaving =
                        when (member) {
                            Member.On -> Interleaving.Incremental
                            is Member.Whole, Member.Off, Member.Other, Member.Invalid -> Interleaving.WholeFirst
                        }
            }
            scan.skipOptionalWhitespace()
            if (scan.done()) break
            if (!scan.take(',')) return Parsed.Malformed
            scan.skipOptionalWhitespace()
            // RFC 8941 §4.2.2: a trailing comma is a failure.
            if (scan.done()) return Parsed.Malformed
        }
        return Parsed.Priority(StreamPriority.Default.withUrgency(urgency).withInterleaving(interleaving))
    }

    /** A Dictionary member's value, as far as this field cares: an Integer, a Boolean, or any other well-formed item. */
    private sealed interface Member {
        class Whole(
            val value: Long,
        ) : Member

        /** `?1`, which a member written with no value also is (RFC 8941 §3.2). */
        data object On : Member

        /** `?0`. */
        data object Off : Member

        /** Any other well-formed item or inner list: nothing here reads it. */
        data object Other : Member

        /** Not an item: the field is malformed. */
        data object Invalid : Member
    }

    /** A cursor over the field value; every reader answers [Member.Invalid], the empty key or false at a syntax error, which leaves the field malformed. */
    private class Scan(
        private val text: String,
    ) {
        private var at = 0

        fun done(): Boolean = at >= text.length

        fun take(c: Char): Boolean {
            if (at < text.length && text[at] == c) {
                at++
                return true
            }
            return false
        }

        fun skipSpaces() {
            while (at < text.length && text[at] == ' ') at++
        }

        fun skipOptionalWhitespace() {
            while (at < text.length && (text[at] == ' ' || text[at] == '\t')) at++
        }

        /** A key (RFC 8941 §3.1.2): a lowercase letter or `*`, then lowercase letters, digits and `_-.*`; the empty string when there is none. */
        fun key(): String {
            val start = at
            if (at >= text.length || !(text[at] in 'a'..'z' || text[at] == '*')) return ""
            at++
            while (at < text.length && (text[at] in 'a'..'z' || text[at] in '0'..'9' || text[at] in "_-.*")) at++
            return text.substring(start, at)
        }

        /** An item or inner list with its parameters (§3.1.1, §3.1.2). */
        fun item(): Member {
            val member: Member =
                if (at < text.length && text[at] == '(') {
                    if (innerList()) Member.Other else Member.Invalid
                } else {
                    bareItem()
                }
            if (member === Member.Invalid || !parameters()) return Member.Invalid
            return member
        }

        private fun innerList(): Boolean {
            take('(')
            while (true) {
                skipSpaces()
                if (take(')')) return true
                if (at >= text.length) return false
                if (bareItem() === Member.Invalid || !parameters()) return false
                if (at < text.length && text[at] != ' ' && text[at] != ')') return false
            }
        }

        /** Zero or more `;key[=item]` parameters (§3.1.2). */
        fun parameters(): Boolean {
            while (take(';')) {
                skipSpaces()
                if (key().isEmpty()) return false
                if (take('=') && bareItem() === Member.Invalid) return false
            }
            return true
        }

        private fun bareItem(): Member {
            if (at >= text.length) return Member.Invalid
            val c = text[at]
            return when {
                c == '-' || c in '0'..'9' -> number()
                c == '"' -> if (string()) Member.Other else Member.Invalid
                c == ':' -> if (binary()) Member.Other else Member.Invalid
                c == '?' -> boolean()
                c in 'a'..'z' || c in 'A'..'Z' || c == '*' -> token()
                else -> Member.Invalid
            }
        }

        /** An Integer (at most 15 digits) or Decimal (at most 12 integer and 3 fraction digits), §3.3.1 and §3.3.2. */
        private fun number(): Member {
            val start = at
            if (take('-')) Unit
            val digitsFrom = at
            while (at < text.length && text[at] in '0'..'9') at++
            val integerDigits = at - digitsFrom
            if (integerDigits == 0) return Member.Invalid
            if (at < text.length && text[at] == '.') {
                if (integerDigits > 12) return Member.Invalid
                at++
                val fractionFrom = at
                while (at < text.length && text[at] in '0'..'9') at++
                val fraction = at - fractionFrom
                if (fraction == 0 || fraction > 3) return Member.Invalid
                return Member.Other
            }
            if (integerDigits > 15) return Member.Invalid
            return Member.Whole(text.substring(start, at).toLong())
        }

        /** A String (§3.3.3): DQUOTE, printable ASCII with `\"` and `\\` escapes, DQUOTE. */
        private fun string(): Boolean {
            take('"')
            while (at < text.length) {
                val c = text[at++]
                when {
                    c == '\\' -> {
                        if (at >= text.length || (text[at] != '"' && text[at] != '\\')) return false
                        at++
                    }
                    c == '"' -> return true
                    c.code !in 0x20..0x7E -> return false
                }
            }
            return false
        }

        /** A Byte Sequence (§3.3.5): colons around base64. */
        private fun binary(): Boolean {
            take(':')
            while (at < text.length && (text[at] in 'A'..'Z' || text[at] in 'a'..'z' || text[at] in '0'..'9' || text[at] in "+/=")) at++
            return take(':')
        }

        /** A Boolean (§3.3.6): `?0` or `?1`. */
        private fun boolean(): Member {
            take('?')
            if (take('1')) return Member.On
            if (take('0')) return Member.Off
            return Member.Invalid
        }

        /** A Token (§3.3.4): an ALPHA or `*`, then tchar, `:` and `/`. */
        private fun token(): Member {
            at++
            while (at < text.length && (text[at].isLetterOrDigit() && text[at].code < 0x80 || text[at] in "!#$%&'*+-.^_`|~:/")) at++
            return Member.Other
        }
    }
}
