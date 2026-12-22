package com.ditchoom.address

/**
 * What an address is for, by the IANA special-purpose address registries
 * ([IPv4](https://www.iana.org/assignments/iana-ipv4-special-registry), [IPv6](https://www.iana.org/assignments/iana-ipv6-special-registry))
 * as they stood on 2026-12-22: [IpAddress.kind] answers it. Only [Public] is meant to be reached across the internet; every other one
 * names this host, this network, or nobody.
 */
public enum class IpKind {
    /** Globally reachable: every address no other kind takes. */
    Public,

    /** `0.0.0.0/8` (RFC 791) and `::` (RFC 4291). Several systems connect `0.0.0.0` to this host itself. */
    Unspecified,

    /** `127.0.0.0/8` (RFC 1122) and `::1` (RFC 4291): this host. */
    Loopback,

    /**
     * An organisation's own network: `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16` (RFC 1918), `fc00::/7` (RFC 4193), the
     * deprecated site-local `fec0::/10` (RFC 3879), and the local-use translation prefix `64:ff9b:1::/48` (RFC 8215).
     */
    Private,

    /** `169.254.0.0/16` (RFC 3927) and `fe80::/10` (RFC 4291): this link. Cloud metadata services answer at `169.254.169.254`. */
    LinkLocal,

    /** `100.64.0.0/10` (RFC 6598): shared address space, between a carrier's NAT and its customers. */
    CarrierNat,

    /** `224.0.0.0/4` (RFC 5771) and `ff00::/8` (RFC 4291): a group, not a host. */
    Multicast,

    /** Examples in documents: `192.0.2.0/24`, `198.51.100.0/24`, `203.0.113.0/24` (RFC 5737), `2001:db8::/32` (RFC 3849), `3fff::/20` (RFC 9637). */
    Documentation,

    /**
     * Set aside, and not globally reachable: protocol assignments (`192.0.0.0/24`, `2001::/23`, without the blocks in them the
     * registries call globally reachable), Teredo (`2001::/32`) and IPv4-compatible IPv6 (`::/96`) whatever IPv4 address they carry,
     * benchmarking (`198.18.0.0/15`, `2001:2::/48`), the deprecated 6to4 relays (`192.88.99.0/24`), `240.0.0.0/4` with the limited
     * broadcast, the discard and dummy prefixes (`100::/64`, `100:0:0:1::/64`), segment routing (`5f00::/16`), and all IPv6 space IANA
     * has not given out as global unicast.
     */
    Reserved,
}

/**
 * What this address is for. An IPv6 address that stands for an IPv4 one ([untranslated]) is what the IPv4 address is: `::ffff:10.0.0.1`,
 * `64:ff9b::10.0.0.1` and `2002:a00:1::` are all [IpKind.Private].
 */
public val IpAddress.kind: IpKind
    get() =
        when (val meant = untranslated()) {
            is IpAddress.V4 -> kindOfV4(meant.bits)
            is IpAddress.V6 -> kindOfV6(meant.hi, meant.lo)
        }

/**
 * The IPv4 address this IPv6 one stands for, as traffic to it ends up there: IPv4-mapped (`::ffff:192.0.2.7`), translated by a NAT64 at
 * the well-known prefix (`64:ff9b::192.0.2.7`, RFC 6052), or 6to4 (`2002:c000:207::`, RFC 3056). Any other address as itself without its
 * interface zone ([IpAddress.withoutZone]). A list of addresses is compared with this: an IPv6 spelling of an IPv4 address, or a zone
 * written after a global one (`2606:4700::1%1`), would pass it by.
 *
 * A NAT64 whose network uses a prefix of its own (RFC 6052 section 2.2) cannot be told from an ordinary address by the address alone:
 * its translations stay as they are.
 */
public fun IpAddress.untranslated(): IpAddress =
    when (this) {
        is IpAddress.V4 -> this
        is IpAddress.V6 ->
            when {
                hi == 0L && lo ushr Int.SIZE_BITS == 0xffffL -> IpAddress.V4(lo.toInt())
                hi == 0x0064_ff9b_0000_0000L && lo ushr Int.SIZE_BITS == 0L -> IpAddress.V4(lo.toInt())
                hi ushr 48 == 0x2002L -> IpAddress.V4((hi ushr 16).toInt())
                else -> withoutZone()
            }
    }

private fun kindOfV4(bits: Int): IpKind {
    fun within(
        network: Int,
        prefix: Int,
    ): Boolean = (bits xor network) ushr (Int.SIZE_BITS - prefix) == 0

    return when {
        within(0x00000000, 8) -> IpKind.Unspecified
        within(0x7F000000, 8) -> IpKind.Loopback
        within(0x0A000000, 8) || within(0xAC100000.toInt(), 12) || within(0xC0A80000.toInt(), 16) -> IpKind.Private
        within(0xA9FE0000.toInt(), 16) -> IpKind.LinkLocal
        within(0x64400000, 10) -> IpKind.CarrierNat
        within(0xE0000000.toInt(), 4) -> IpKind.Multicast
        within(0xC0000200.toInt(), 24) || within(0xC6336400.toInt(), 24) || within(0xCB007100.toInt(), 24) -> IpKind.Documentation
        // The PCP (RFC 7723) and TURN (RFC 8155) anycast addresses are globally reachable inside a block that is not.
        bits == 0xC0000009.toInt() || bits == 0xC000000A.toInt() -> IpKind.Public
        within(0xC0000000.toInt(), 24) || within(0xC6120000.toInt(), 15) || within(0xC0586300.toInt(), 24) -> IpKind.Reserved
        within(0xF0000000.toInt(), 4) -> IpKind.Reserved
        else -> IpKind.Public
    }
}

private fun kindOfV6(
    hi: Long,
    lo: Long,
): IpKind {
    // Whether the first [prefix] bits, at most 64, are those of [network].
    fun within(
        network: Long,
        prefix: Int,
    ): Boolean = (hi xor network) ushr (Long.SIZE_BITS - prefix) == 0L

    return when {
        hi == 0L && lo == 0L -> IpKind.Unspecified
        hi == 0L && lo == 1L -> IpKind.Loopback
        // Compared shifted: a literal with the top bit set is no Long.
        hi ushr 54 == 0x3faL -> IpKind.LinkLocal
        hi ushr 56 == 0xffL -> IpKind.Multicast
        hi ushr 57 == 0x7eL || hi ushr 54 == 0x3fbL || within(0x0064_ff9b_0001_0000L, 48) -> IpKind.Private
        within(0x2001_0db8_0000_0000L, 32) || within(0x3fff_0000_0000_0000L, 20) -> IpKind.Documentation
        within(0x2001_0000_0000_0000L, 23) -> if (isGlobalAssignment(hi, lo)) IpKind.Public else IpKind.Reserved
        // 2000::/3 is the one block IANA gives out as global unicast.
        within(0x2000_0000_0000_0000L, 3) -> IpKind.Public
        else -> IpKind.Reserved
    }
}

/** The blocks of `2001::/23` the registry calls globally reachable. */
private fun isGlobalAssignment(
    hi: Long,
    lo: Long,
): Boolean =
    // PCP (RFC 7723), TURN (RFC 8155) and DNS-SD registration (RFC 9665) anycast: 2001:1::1, ::2 and ::3.
    (hi == 0x2001_0001_0000_0000L && lo in 1L..3L) ||
        // AMT, 2001:3::/32 (RFC 7450).
        hi ushr 32 == 0x2001_0003L ||
        // AS112, 2001:4:112::/48 (RFC 7535).
        hi ushr 16 == 0x2001_0004_0112L ||
        // ORCHIDv2, 2001:20::/28 (RFC 7343), and drone remote ids, 2001:30::/28 (RFC 9374).
        hi ushr 36 == 0x2001_002L ||
        hi ushr 36 == 0x2001_003L
