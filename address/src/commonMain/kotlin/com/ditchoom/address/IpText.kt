package com.ditchoom.address

// The one IP-literal parser and formatter. Pure text to number and back: no I/O, no system call, no platform type.

private const val IPV4_OCTETS = 4
private const val OCTET_MAX = 255
private const val MAX_OCTET_DIGITS = 3
private const val BITS_PER_OCTET = 8
private const val IPV6_GROUPS = 8
private const val GROUP_BITS = 16
private const val GROUPS_PER_LONG = 4
private const val MAX_GROUP_DIGITS = 4
private const val HEX_RADIX = 16
private const val MAX_ZONE_DIGITS = 18
private const val OCTET_MASK = 0xff
private const val GROUP_MASK = 0xffffL
private const val MAPPED_PREFIX_LO = 0xffffL
private const val MAPPED_SHIFT = 32

internal fun parseIpAddress(text: String): IpParse =
    when {
        text.isEmpty() -> IpParse.Invalid(text, IpProblem.Empty)
        ':' in text -> parseV6(text)
        else ->
            when (val bits = v4Bits(text, 0, text.length)) {
                is V4Bits.Bits -> IpParse.Parsed(IpAddress.V4(bits.value))
                is V4Bits.Bad -> IpParse.Invalid(text, IpProblem.BadIpv4(bits.at))
            }
    }

private sealed interface V4Bits {
    class Bits(
        val value: Int,
    ) : V4Bits

    class Bad(
        val at: Int,
    ) : V4Bits
}

/** The dotted IPv4 address in `text[from, to)`. */
private fun v4Bits(
    text: String,
    from: Int,
    to: Int,
): V4Bits {
    var bits = 0
    var octets = 0
    var i = from
    while (i <= to) {
        val start = i
        var value = 0
        while (i < to && text[i] in '0'..'9') {
            value = value * 10 + (text[i] - '0')
            i++
            if (i - start > MAX_OCTET_DIGITS) return V4Bits.Bad(start + MAX_OCTET_DIGITS)
        }
        if (i == start || value > OCTET_MAX) return V4Bits.Bad(if (i == start) i else start)
        bits = (bits shl BITS_PER_OCTET) or value
        octets++
        if (i == to) break
        if (text[i] != '.' || octets == IPV4_OCTETS) return V4Bits.Bad(i)
        i++
    }
    return if (octets == IPV4_OCTETS) V4Bits.Bits(bits) else V4Bits.Bad(to)
}

private fun parseV6(text: String): IpParse {
    val zoneAt = text.indexOf('%')
    val bodyEnd = if (zoneAt >= 0) zoneAt else text.length
    val zone =
        if (zoneAt < 0) {
            Zone.None
        } else {
            when (val named = zoneOf(text, zoneAt + 1)) {
                is ZoneOf.Named -> named.zone
                ZoneOf.NoInterface -> return IpParse.Invalid(text, IpProblem.BadZone(zoneAt + 1))
            }
        }
    val words = LongArray(IPV6_GROUPS)
    var count = 0
    var gap = -1
    var i = 0
    if (text.startsWith("::")) {
        gap = 0
        i = 2
    } else if (text[0] == ':') {
        return bad(text, 0)
    }
    while (i < bodyEnd) {
        val start = i
        while (i < bodyEnd && (text[i] in '0'..'9' || text[i] in 'a'..'f' || text[i] in 'A'..'F' || text[i] == '.')) i++
        if (i == start) return bad(text, start)
        if ('.' in text.substring(start, i)) {
            val tail = v4Bits(text, start, i)
            if (i != bodyEnd || count + 2 > IPV6_GROUPS || tail !is V4Bits.Bits) {
                return bad(text, if (tail is V4Bits.Bad) tail.at else i)
            }
            words[count++] = ((tail.value ushr GROUP_BITS).toLong()) and GROUP_MASK
            words[count++] = tail.value.toLong() and GROUP_MASK
            break
        }
        if (i - start > MAX_GROUP_DIGITS) return bad(text, start + MAX_GROUP_DIGITS)
        if (count == IPV6_GROUPS) return bad(text, start)
        words[count++] = text.substring(start, i).toLong(HEX_RADIX)
        if (i == bodyEnd) break
        if (text[i] != ':') return bad(text, i)
        i++
        if (i < bodyEnd && text[i] == ':') {
            if (gap >= 0) return bad(text, i)
            gap = count
            i++
        } else if (i == bodyEnd) {
            return bad(text, i)
        }
    }
    val complete = if (gap < 0) count == IPV6_GROUPS else count < IPV6_GROUPS
    if (!complete) return bad(text, bodyEnd)
    val all = LongArray(IPV6_GROUPS)
    if (gap < 0) {
        words.copyInto(all)
    } else {
        words.copyInto(all, 0, 0, gap)
        words.copyInto(all, IPV6_GROUPS - (count - gap), gap, count)
    }
    var hi = 0L
    var lo = 0L
    for (g in 0 until GROUPS_PER_LONG) hi = (hi shl GROUP_BITS) or all[g]
    for (g in GROUPS_PER_LONG until IPV6_GROUPS) lo = (lo shl GROUP_BITS) or all[g]
    return IpParse.Parsed(IpAddress.V6(hi, lo, zone))
}

private fun bad(
    text: String,
    at: Int,
): IpParse = IpParse.Invalid(text, IpProblem.BadIpv6(at))

private sealed interface ZoneOf {
    class Named(
        val zone: Zone,
    ) : ZoneOf

    data object NoInterface : ZoneOf
}

/** The zone named by the text from index [from] to its end. */
private fun zoneOf(
    text: String,
    from: Int,
): ZoneOf {
    if (from >= text.length) return ZoneOf.NoInterface
    val name = text.substring(from)
    if (name.all { it in '0'..'9' }) {
        return if (name.length <= MAX_ZONE_DIGITS) ZoneOf.Named(Zone.Index(InterfaceIndex(name.toLong()))) else ZoneOf.NoInterface
    }
    if (name.any { it == '%' || it == '/' || it == '[' || it == ']' || it.isWhitespace() }) return ZoneOf.NoInterface
    return ZoneOf.Named(Zone.Named(InterfaceName(name)))
}

internal fun formatV4(bits: Int): String =
    buildString {
        for (shift in intArrayOf(24, 16, 8, 0)) {
            if (isNotEmpty()) append('.')
            append((bits ushr shift) and OCTET_MASK)
        }
    }

/** RFC 5952: lower case, no leading zeros, the longest run of two or more zero groups as `::` (the first of equals). */
internal fun formatV6(
    hi: Long,
    lo: Long,
    zone: Zone,
): String {
    val body =
        if (hi == 0L && (lo ushr MAPPED_SHIFT) == MAPPED_PREFIX_LO) {
            "::ffff:" + formatV4(lo.toInt())
        } else {
            compressed(IntArray(IPV6_GROUPS) { group(hi, lo, it) })
        }
    return if (zone == Zone.None) body else "$body%$zone"
}

private fun group(
    hi: Long,
    lo: Long,
    index: Int,
): Int {
    val half = if (index < GROUPS_PER_LONG) hi else lo
    return ((half ushr (GROUP_BITS * (GROUPS_PER_LONG - 1 - index % GROUPS_PER_LONG))) and GROUP_MASK).toInt()
}

private fun compressed(groups: IntArray): String {
    var bestStart = -1
    var bestLength = 0
    var i = 0
    while (i < groups.size) {
        if (groups[i] != 0) {
            i++
            continue
        }
        val start = i
        while (i < groups.size && groups[i] == 0) i++
        if (i - start > bestLength) {
            bestStart = start
            bestLength = i - start
        }
    }
    if (bestLength < 2) return groups.joinToString(":") { it.toString(HEX_RADIX) }
    val head = groups.take(bestStart).joinToString(":") { it.toString(HEX_RADIX) }
    val tail = groups.drop(bestStart + bestLength).joinToString(":") { it.toString(HEX_RADIX) }
    return "$head::$tail"
}
