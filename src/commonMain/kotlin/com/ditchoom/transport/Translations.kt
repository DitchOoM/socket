package com.ditchoom.transport

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpKind
import com.ditchoom.address.kind

/** What a network's NAT64 makes of an address. */
internal sealed interface Translated {
    /** The network does not translate it: it is an IPv4 address or not a public one, was not looked for, or the network's answer says so. */
    data object Not : Translated

    /** Traffic to it goes to the IPv4 [address]. */
    class To(
        val address: IpAddress.V4,
    ) : Translated

    /** The network could not be asked, for [why]. */
    class Unknown(
        val why: ResolveFailure,
    ) : Translated
}

/** Which IPv6 addresses this device's network translates to IPv4 ones, by a prefix of the network's own (RFC 6052 section 2.2). */
internal sealed interface Translations {
    /** Not looked for: the address is taken as it is. */
    data object NotLookedFor : Translations

    /**
     * Found as RFC 7050 says: [resolver], the network's own, is asked for `ipv4only.arpa`, which has only IPv4 addresses, so an IPv6 one
     * it answers was made with the network's prefix. Only the addresses themselves say that a network translates nothing: the name always has
     * its two IPv4 ones, so any answer without them tells only that the network was not heard.
     *
     * One case cannot be told: a resolver that answers for IPv4 and fails for IPv6 alone looks like a network without a prefix.
     */
    class ByDns(
        val resolver: HostResolver,
    ) : Translations

    companion object {
        val ofThisPlatform: Translations = platformTranslations()
    }
}

/**
 * Where a device may be on an IPv6-only network with a NAT64 of its own, which is the phones and Apple's systems: [Translations.ByDns].
 * Elsewhere [Translations.NotLookedFor], as it costs a query for each dial.
 */
internal expect fun platformTranslations(): Translations

/** What becomes of traffic to [address]. Only a public IPv6 address is looked for: every other one is judged as it is. */
internal suspend fun Translations.of(address: IpAddress): Translated =
    when (this) {
        Translations.NotLookedFor -> Translated.Not
        is Translations.ByDns ->
            if (address is IpAddress.V6 && address.kind == IpKind.Public) translatedBy(resolver, address) else Translated.Not
    }

private val ipv4Only = Host("ipv4only.arpa") as Host.Name

private suspend fun translatedBy(
    resolver: HostResolver,
    address: IpAddress.V6,
): Translated =
    when (val answer = resolver.resolve(ipv4Only)) {
        is Resolution.NoAddress -> Translated.Unknown(ResolveFailure.Unexplained)
        is Resolution.Failed -> Translated.Unknown(answer.why)
        is Resolution.Resolved -> translatedBy(answer.candidates, address)
    }

private fun translatedBy(
    made: List<IpAddress>,
    address: IpAddress.V6,
): Translated {
    var heard = false
    for (one in made) {
        when (one) {
            is IpAddress.V4 -> heard = heard || isWellKnown(one.bits)
            is IpAddress.V6 ->
                for (length in PREFIX_LENGTHS) {
                    if (!isWellKnown(v4Within(one, length))) continue
                    if (samePrefix(one, address, length)) return Translated.To(IpAddress.V4(v4Within(address, length)))
                    heard = true
                }
        }
    }
    return if (heard) Translated.Not else Translated.Unknown(ResolveFailure.Unexplained)
}

private fun isWellKnown(v4: Int): Boolean = v4 == WELL_KNOWN_170 || v4 == WELL_KNOWN_171

/** The prefix lengths of RFC 6052 section 2.2. */
private val PREFIX_LENGTHS = intArrayOf(96, 64, 56, 48, 40, 32)

/** 192.0.0.170 and 192.0.0.171, the addresses of `ipv4only.arpa` (RFC 7050 section 2.2). */
private const val WELL_KNOWN_170 = -0x3fffff56
private const val WELL_KNOWN_171 = -0x3fffff55

/** The IPv4 address after a prefix of [length] bits: whole for 96, else around bits 64 to 71, which carry nothing (RFC 6052 section 2.2). */
private fun v4Within(
    address: IpAddress.V6,
    length: Int,
): Int {
    if (length == 96) return address.lo.toInt()
    val inHi = Long.SIZE_BITS - length
    val upper = address.hi and ((1L shl inHi) - 1)
    // A shift by all 64 bits is a shift by none, so the case with nothing after the gap is its own.
    val afterGap = if (inHi == Int.SIZE_BITS) 0L else (address.lo shl 8) ushr (Int.SIZE_BITS + inHi)
    return ((upper shl (Int.SIZE_BITS - inHi)) or afterGap).toInt()
}

private fun samePrefix(
    a: IpAddress.V6,
    b: IpAddress.V6,
    length: Int,
): Boolean =
    if (length == 96) {
        a.hi == b.hi && a.lo ushr Int.SIZE_BITS == b.lo ushr Int.SIZE_BITS
    } else {
        (a.hi xor b.hi) ushr (Long.SIZE_BITS - length) == 0L
    }
