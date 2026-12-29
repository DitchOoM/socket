package com.ditchoom.address

import kotlin.jvm.JvmInline

// The rules every reading of a host shares (RFC 3986 section 3.2.2, the URL Standard's "ends in a number", RFC 1035's lengths, RFC 6874 not
// offered). They are written once, over octets read through a lambda, so a parser that holds text (Host.parse, Port.parse, IpAddress.parse)
// and a parser that holds the bytes of a head (the Host field, a request target, :authority) apply the same rules and neither allocates to ask.

/**
 * What [readAuthority] made of `host[:port]`: where it and its host end and its port, or that it is none. One `Long` and no object, so a head
 * is read without allocating; the parts are reachable only through [fold], which makes the caller answer for the text that is no authority.
 */
@InternalAddressApi
@JvmInline
public value class AuthorityRead
    @PublishedApi
    internal constructor(
        @PublishedApi internal val raw: Long,
    ) {
        /** [read] with the end of the authority, the end of its host and its port (0: none was written), or [invalid]. */
        public inline fun <R> fold(
            read: (end: Int, hostEnd: Int, port: Int) -> R,
            invalid: () -> R,
        ): R =
            if (raw < 0) {
                invalid()
            } else {
                read((raw ushr Int.SIZE_BITS).toInt(), (raw.toInt() ushr PORT_BITS) and Port.MAX, raw.toInt() and Port.MAX)
            }

        @PublishedApi
        internal companion object {
            const val PORT_BITS: Int = 16

            // A host is at most a name of 253 octets and its root's dot, so its end fits beside the port.
            fun of(
                end: Int,
                hostEnd: Int,
                port: Int,
            ): AuthorityRead = AuthorityRead((end.toLong() shl Int.SIZE_BITS) or (hostEnd shl PORT_BITS or port).toLong())
        }
    }

/**
 * The octets `0 until length` read through [octet] as `host[:port]`, up to the first one that [ends] it: a host [Host.parse] accepts (an IPv6
 * literal in brackets, no octet above 0x7F) and a port [Port.parse] accepts, or none: the colon of `host:` with no digits is no port (RFC 3986 section 3.2.3). A name and a port are read once, octet by octet.
 */
@InternalAddressApi
public inline fun readAuthority(
    length: Int,
    ends: (Int) -> Boolean,
    octet: (Int) -> Int,
): AuthorityRead {
    val hostEnd =
        if (length > 0 && octet(0) == '['.code) {
            var close = 1
            while (close < length && octet(close) != ']'.code) close++
            if (close == length || scanIpv6(1, close, octet) { _, _ -> } < 0) return AuthorityRead(-1)
            close + 1
        } else {
            scanHost(
                length,
                ends = { it == ':'.code || ends(it) },
                otherwise = { false },
                octet = octet,
                refused = { return AuthorityRead(-1) },
            )
        }
    if (hostEnd == length || ends(octet(hostEnd))) return AuthorityRead.of(hostEnd, hostEnd, 0)
    if (octet(hostEnd) != ':'.code) return AuthorityRead(-1)
    var end = hostEnd + 1
    // RFC 3986 section 3.2.3: a colon with no digits behind it is no port, as none at all.
    if (end == length || ends(octet(end))) return AuthorityRead.of(end, hostEnd, 0)
    val port =
        scanPort(end, length) {
            val c = octet(it)
            end = it + 1
            if (ends(c)) {
                end = it
                PORT_ENDS
            } else {
                c
            }
        }
    return if (port < 0) AuthorityRead(-1) else AuthorityRead.of(end, hostEnd, port)
}

/**
 * The host at the start of the octets `0 until length`, a name or an IPv4 address, which ends at the first octet that [ends] it or at
 * [length]; its end is the answer. Nothing is allocated unless the text is refused, and then [refused] is called with the typed reason and
 * does not return. The rules:
 *
 *  - the characters of a name are letters, digits, `-` and `_`, and those [otherwise] names, which the caller maps itself ([Host.parse]
 *    punycodes the characters above 0x7F) ([HostProblem.Forbidden]);
 *  - a label is 1 to 63 octets ([HostProblem.EmptyLabel], [HostProblem.LabelTooLong]) and a name at most 253 without its root
 *    ([HostProblem.NameTooLong]); a label of mapped characters is held to its own length by who maps it, which is never shorter;
 *  - a last label that is a number in any form the URL Standard's "ends in a number" names (decimal digits, `0x` and hex digits, a bare
 *    `0x`; one trailing dot is allowed) is an IPv4 address of four decimal octets, or the host is refused
 *    ([HostProblem.NumericLastLabel]): it is never a name, so no resolver ever reads it in another base;
 *  - an IPv4 octet has no leading zero (RFC 3986 dec-octet);
 *  - one trailing dot is the root of an absolute name, more are refused ([HostProblem.TrailingDots]); only dots is no host
 *    ([HostProblem.Empty]).
 *
 * The length it scanned is for who needs it; a caller that only wants the refusals (through [refused]) drops it.
 */
@IgnorableReturnValue
@PublishedApi
internal inline fun scanHost(
    length: Int,
    ends: (Int) -> Boolean,
    otherwise: (Int) -> Boolean,
    octet: (Int) -> Int,
    refused: (HostProblem) -> Nothing,
): Int {
    var label = 0
    var trailing = 0
    var labelLength = 0
    var allDigits = true
    var hex = 0 // 0 nothing yet, 1 after a leading 0, 2 after 0x and hex digits so far, -1 not a hex form
    var beforeTrailing = false
    var i = 0
    while (i < length) {
        val c = octet(i)
        if (ends(c)) break
        if (c == '.'.code) {
            if (trailing == 0) {
                if (labelLength > MAX_LABEL_OCTETS) refused(HostProblem.LabelTooLong(label))
                beforeTrailing = labelLength > 0 && (allDigits || hex == 2)
                label++
            }
            trailing++
            labelLength = 0
            allDigits = true
            hex = 0
        } else {
            // A dot opened the text, or two stood together: an empty label is before this octet.
            if (trailing > 1 || trailing == i && i > 0) refused(HostProblem.EmptyLabel)
            val digit = c in '0'.code..'9'.code
            val letter = c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code
            if (!(digit || letter || c == '-'.code || c == '_'.code || otherwise(c))) {
                refused(HostProblem.Forbidden(i))
            }
            trailing = 0
            if (!digit) allDigits = false
            hex =
                when {
                    labelLength == 0 -> if (c == '0'.code) 1 else -1
                    labelLength == 1 -> if (hex == 1 && (c == 'x'.code || c == 'X'.code)) 2 else -1
                    else -> if (hex == 2 && hexDigit(c) >= 0) 2 else -1
                }
            labelLength++
        }
        i++
    }
    if (i == trailing) refused(HostProblem.Empty)
    if (trailing > 1) refused(HostProblem.TrailingDots)
    if (labelLength > MAX_LABEL_OCTETS) refused(HostProblem.LabelTooLong(label))
    val end = i - trailing
    if (end > MAX_NAME_OCTETS) refused(HostProblem.NameTooLong)
    val numeric = if (trailing == 1) beforeTrailing else allDigits || hex == 2
    if (numeric && dottedDecimal(0, end, octet) < 0) refused(HostProblem.NumericLastLabel)
    return i
}

/**
 * The dotted decimal IPv4 address in `[from, to)`: four octets of one to three digits, each at most 255 and none with a leading zero
 * (RFC 3986 dec-octet). Its 32 bits when it is one; when it is none, `-(at + 1)` for the index it stopped at.
 */
@PublishedApi
internal inline fun dottedDecimal(
    from: Int,
    to: Int,
    octet: (Int) -> Int,
): Long {
    var bits = 0L
    var octets = 0
    var i = from
    while (i <= to) {
        val start = i
        var value = 0
        while (i < to && octet(i) in '0'.code..'9'.code) {
            value = value * 10 + (octet(i) - '0'.code)
            i++
            if (i - start > 3) return -(start + 3) - 1L
        }
        if (i == start) return -i - 1L
        if (value > 255 || (i - start > 1 && octet(start) == '0'.code)) return -start - 1L
        bits = (bits shl 8) or value.toLong()
        octets++
        if (i == to) break
        if (octet(i) != '.'.code || octets == 4) return -i - 1L
        i++
    }
    return if (octets == 4) bits else -to - 1L
}

/**
 * The IPv6 address in `[from, to)`, no brackets and no zone: up to eight groups of one to four hex digits, one `::` for what is left out,
 * and an IPv4 tail as [dottedDecimal] reads it. [group] is given each group written, in order. The answer is how many there were, plus
 * 16 times one more than the index the `::` stands before (0: there was none); when the text is no address, `-(at + 1)` for the index it
 * stopped at.
 */
@PublishedApi
internal inline fun scanIpv6(
    from: Int,
    to: Int,
    octet: (Int) -> Int,
    group: (index: Int, value: Int) -> Unit,
): Int {
    var count = 0
    var gap = 0
    var i = from
    if (to - from < 2) return -from - 1
    if (octet(from) == ':'.code) {
        if (octet(from + 1) != ':'.code) return -from - 1
        gap = 1
        i += 2
    }
    while (i < to) {
        val start = i
        var value = 0
        while (i < to && hexDigit(octet(i)) >= 0) {
            value = (value shl 4) or hexDigit(octet(i))
            i++
        }
        if (i < to && octet(i) == '.'.code) {
            val tail = dottedDecimal(start, to, octet)
            if (tail < 0) return tail.toInt()
            if (count > IPV6_GROUPS - 2) return -start - 1
            group(count, (tail ushr 16).toInt())
            group(count + 1, (tail and 0xffff).toInt())
            count += 2
            i = to
            break
        }
        if (i == start) return -start - 1
        if (i - start > 4) return -(start + 4) - 1
        if (count == IPV6_GROUPS) return -start - 1
        group(count, value)
        count++
        if (i == to) break
        if (octet(i) != ':'.code) return -i - 1
        i++
        if (i == to) return -i - 1
        if (octet(i) == ':'.code) {
            if (gap != 0) return -i - 1
            gap = count + 1
            i++
        }
    }
    val complete = if (gap == 0) count == IPV6_GROUPS else count < IPV6_GROUPS
    return if (complete) count + (gap shl 4) else -to - 1
}

/** The port in `[from, to)`, or up to the octet [PORT_ENDS]: decimal digits, 1 to 65535. Its number; when it is none, [PORT_NOT_DECIMAL], [PORT_ZERO] or [PORT_ABOVE_MAX]. */
@PublishedApi
internal inline fun scanPort(
    from: Int,
    to: Int,
    octet: (Int) -> Int,
): Int {
    var number = 0
    var digits = 0
    for (i in from until to) {
        val c = octet(i)
        if (c == PORT_ENDS) break
        digits++
        if (c !in '0'.code..'9'.code) return PORT_NOT_DECIMAL
        if (number <= Port.MAX) number = number * 10 + (c - '0'.code)
    }
    return if (digits == 0) {
        PORT_NOT_DECIMAL
    } else if (number == 0) {
        PORT_ZERO
    } else if (number > Port.MAX) {
        PORT_ABOVE_MAX
    } else {
        number
    }
}

@PublishedApi
internal fun hexDigit(c: Int): Int =
    when (c) {
        in '0'.code..'9'.code -> c - '0'.code
        in 'a'.code..'f'.code -> c - 'a'.code + 10
        in 'A'.code..'F'.code -> c - 'A'.code + 10
        else -> -1
    }

@PublishedApi internal const val MAX_LABEL_OCTETS: Int = 63

@PublishedApi internal const val MAX_NAME_OCTETS: Int = 253

@PublishedApi internal const val IPV6_GROUPS: Int = 8

@PublishedApi internal const val PORT_ENDS: Int = -1

@PublishedApi internal const val PORT_NOT_DECIMAL: Int = -1

@PublishedApi internal const val PORT_ZERO: Int = -2

@PublishedApi internal const val PORT_ABOVE_MAX: Int = -3
