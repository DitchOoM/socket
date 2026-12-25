package com.ditchoom.address

// The one IP-literal parser and formatter. Pure text to number and back: no I/O, no system call, no platform type.

private const val GROUP_BITS = 16
private const val GROUPS_PER_LONG = 4
private const val HEX_RADIX = 16
private const val MAX_ZONE_DIGITS = 18
private const val OCTET_MASK = 0xff
private const val GROUP_MASK = 0xffffL
private const val COUNT_MASK = 0xf
private const val GAP_SHIFT = 4
private const val MAPPED_PREFIX_LO = 0xffffL
private const val MAPPED_SHIFT = 32

internal fun parseIpAddress(text: String): IpParse =
    when {
        text.isEmpty() -> IpParse.Invalid(text, IpProblem.Empty)
        ':' in text -> parseV6(text)
        else ->
            dottedDecimal(0, text.length) { text[it].code }.let { bits ->
                if (bits < 0) {
                    IpParse.Invalid(text, IpProblem.BadIpv4((-bits - 1).toInt()))
                } else {
                    IpParse.Parsed(IpAddress.V4(bits.toInt()))
                }
            }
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
    val read = scanIpv6(0, bodyEnd, { text[it].code }) { index, value -> words[index] = value.toLong() }
    if (read < 0) return IpParse.Invalid(text, IpProblem.BadIpv6(-read - 1))
    val count = read and COUNT_MASK
    val gap = (read ushr GAP_SHIFT) - 1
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
