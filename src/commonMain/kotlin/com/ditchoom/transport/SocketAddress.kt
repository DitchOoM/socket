package com.ditchoom.transport

import com.ditchoom.udp.AddressedDatagramSink
import com.ditchoom.udp.UdpSocket

/** The IP address family of a [SocketAddress]. */
@ExperimentalDatagramApi
enum class AddressFamily {
    IPv4,
    IPv6,
}

/**
 * A **resolved** network endpoint that **owns its platform representation** from construction.
 *
 * This is the make-or-break type of the datagram substrate. Three pulls must hold at once:
 *
 * 1. **Inspectable** — [host] / [port] / [family] are readable for ICE candidate gathering and
 *    logging.
 * 2. **Zero-alloc handoff to a native engine** — a platform actual (quiche's `send_info.to` /
 *    `recv_info.from` FFI) reads the backing `sockaddr` pointer without re-resolving, via a
 *    platform SPI extension (e.g. `internal fun SocketAddress.nativeSockAddr()`), not part of this
 *    common surface.
 * 3. **Zero-alloc reuse as a send target across MANY distinct peers** — `send(payload, to)` on a
 *    relay fanning out to N peers must not allocate, even when `to` differs every call. Because a
 *    [SocketAddress] carries its resolved form (a pinned `sockaddr` on native, an interned
 *    `InetSocketAddress` on JVM) from construction, the send path is a pointer/field read, never a
 *    resolve-and-pin. This deletes the `PathKey → InetSocketAddress` reconstruction that today's
 *    1-entry `lastDest` cache exists to amortize.
 *
 * **Resolved-only (decision §10.1):** DNS happens once, out of band, via [Companion.resolve] — the
 * sole suspending entry point — or [Companion.ofLiteral] for numeric IPs. A
 * [send][AddressedDatagramSink.send] therefore never suspends on resolution and stays zero-alloc; ICE
 * gathers pre-resolved candidates.
 *
 * **Value semantics:** implementations must be usable as a map key (a demux routing table keys by
 * peer), so [equals] / [hashCode] compare the resolved endpoint, not object identity.
 */
@ExperimentalDatagramApi
interface SocketAddress {
    /** The address as text — an IP literal (numeric), inspectable for ICE and logging. */
    val host: String

    /** The UDP port. */
    val port: Int

    /** The IP address family. */
    val family: AddressFamily

    @ExperimentalDatagramApi
    companion object {
        /**
         * Wrap an already-numeric [ip]:[port] with **no DNS** — the ICE / literal-IP fast path.
         *
         * @throws IllegalArgumentException if [ip] is not a valid IPv4 or IPv6 literal, or [port]
         *   is out of range.
         */
        fun ofLiteral(
            ip: String,
            port: Int,
        ): SocketAddress = LiteralSocketAddress.parse(ip, port)

        /**
         * Resolve [host]:[port] to a [SocketAddress]. The **only** suspending / DNS entry point.
         *
         * Numeric literals resolve synchronously here (delegating to [ofLiteral]); real hostname
         * resolution is done by the platform's resolver, which the first use of [UdpSocket] installs.
         * Until then, resolving a non-literal host throws.
         */
        suspend fun resolve(
            host: String,
            port: Int,
        ): SocketAddress = resolver.resolve(host, port)

        /**
         * Install the platform hostname [resolver] that backs [resolve]. [UdpSocket] calls this once
         * with a DNS resolver for its platform; until then [resolve] handles numeric literals only and
         * throws for hostnames. Last install wins; idempotent to re-install
         * the same resolver.
         */
        fun installResolver(resolver: SocketAddressResolver) {
            this.resolver = resolver
        }

        /**
         * Pluggable hostname resolver. Defaults to a literal-only resolver; [UdpSocket] installs a
         * platform DNS resolver via [installResolver]. The backing field is internal so it is not part of
         * the locked public/ABI surface — [installResolver] is the only public mutator.
         */
        internal var resolver: SocketAddressResolver = LiteralOnlyResolver
    }
}

/**
 * Resolves a host/port to a [SocketAddress]. Each platform's [UdpSocket] installs its own via
 * [SocketAddress.installResolver]; before that there is only [LiteralOnlyResolver].
 */
@ExperimentalDatagramApi
fun interface SocketAddressResolver {
    suspend fun resolve(
        host: String,
        port: Int,
    ): SocketAddress
}

/** The default resolver: numeric literals only. [UdpSocket] installs one that does DNS. */
@ExperimentalDatagramApi
internal object LiteralOnlyResolver : SocketAddressResolver {
    override suspend fun resolve(
        host: String,
        port: Int,
    ): SocketAddress =
        LiteralSocketAddress.parseOrNull(host, port)
            ?: throw UnsupportedOperationException(
                "only numeric IP literals resolve before UdpSocket is first used; host '$host' needs its DNS resolver.",
            )
}

/**
 * The common, platform-independent [SocketAddress]: a normalized IP literal that owns its resolved
 * byte form. Reusing it as a send target is a field read (zero-alloc). The platforms
 * supply subtypes that additionally carry a pinned `sockaddr` / interned `InetSocketAddress` exposed
 * through a platform SPI; this one is sufficient for an in-memory channel and the conformance suite.
 */
@ExperimentalDatagramApi
internal class LiteralSocketAddress private constructor(
    override val host: String,
    override val port: Int,
    override val family: AddressFamily,
    /**
     * Normalized address, packed into two longs (IPv4 → low 32 bits of [lo], [hi]=0; IPv6 → 16
     * bytes across [hi]+[lo]) — the equality/hash basis. Primitive storage keeps reuse as a send
     * target zero-alloc and mirrors the existing quiche `PathKey` (family, hi, lo) encoding.
     */
    private val hi: Long,
    private val lo: Long,
) : SocketAddress {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LiteralSocketAddress) return false
        return port == other.port && family == other.family && hi == other.hi && lo == other.lo
    }

    override fun hashCode(): Int {
        var h = (hi xor lo).hashCode()
        h = 31 * h + port
        h = 31 * h + family.ordinal
        return h
    }

    override fun toString(): String = if (family == AddressFamily.IPv6) "[$host]:$port" else "$host:$port"

    companion object {
        fun parse(
            ip: String,
            port: Int,
        ): SocketAddress =
            parseOrNull(ip, port)
                ?: throw IllegalArgumentException("Not a valid IP literal: '$ip'")

        fun parseOrNull(
            ip: String,
            port: Int,
        ): SocketAddress? {
            require(port in 0..PORT_MAX) { "port out of range: $port" }
            parseIpv4(ip)?.let { return LiteralSocketAddress(ip, port, AddressFamily.IPv4, 0L, pack(it, BITS_PER_BYTE)) }
            return parseIpv6(ip)?.let { words ->
                val hi = pack(words.take(WORDS_PER_LONG), BITS_PER_WORD)
                val lo = pack(words.drop(WORDS_PER_LONG), BITS_PER_WORD)
                LiteralSocketAddress(ip, port, AddressFamily.IPv6, hi, lo)
            }
        }
    }
}

// ── IP-literal parsing (file-private) ─────────────────────────────────────────────────────────────
// Pure String→number helpers, kept at file scope so each is its own small, independently analyzable
// function (the parser was one 26-branch method before). No I/O, no experimental types.

/** Highest valid UDP port. */
private const val PORT_MAX = 65535

/** Bytes in an IPv4 address / a dotted-quad's group count. */
private const val IPV4_BYTE_COUNT = 4

/** Bits in an IPv6 group. */
private const val BITS_PER_WORD = 16

/** Groups in half an IPv6 address: one of the two longs it packs into. */
private const val WORDS_PER_LONG = 4

/** 16-bit groups (hextets) in an IPv6 address. */
private const val IPV6_WORD_COUNT = 8

/** Bits in a byte — the shift between a byte and its place in a word/long. */
private const val BITS_PER_BYTE = 8

/** Largest value of an IPv4 octet. */
private const val OCTET_MAX = 255

/** Maximum decimal digits in an IPv4 octet. */
private const val MAX_OCTET_DIGITS = 3

/** Maximum hex digits in an IPv6 group. */
private const val MAX_HEX_GROUP_DIGITS = 4

/** Radix of an IPv6 hex group. */
private const val HEX_RADIX = 16

/** The valid characters of an IPv6 hex group. */
private const val HEX_DIGITS = "0123456789abcdefABCDEF"

/** [groups] of [bits] bits each, the first the highest, as one number. */
private fun pack(
    groups: List<Int>,
    bits: Int,
): Long = groups.fold(0L) { packed, group -> (packed shl bits) or group.toLong() }

/** Parse dotted-quad IPv4 into its 4 octets, or null if not a valid IPv4 literal. */
private fun parseIpv4(s: String): List<Int>? {
    val parts = s.split('.')
    if (parts.size != IPV4_BYTE_COUNT) return null
    val octets = parts.mapNotNull { parseOctet(it) }
    return octets.takeIf { it.size == IPV4_BYTE_COUNT }
}

/** Parse a single decimal IPv4 octet (0..255, no more than 3 digits), or null if invalid. */
private fun parseOctet(p: String): Int? {
    if (p.isEmpty() || p.length > MAX_OCTET_DIGITS || p.any { it !in '0'..'9' }) return null
    val v = p.toIntOrNull()
    return if (v == null || v > OCTET_MAX) null else v
}

/**
 * Parse an IPv6 literal (with `::` compression and optional embedded IPv4 tail) into its 8 words, or
 * null if not a valid IPv6 literal. Zone ids (`%eth0`) are stripped.
 */
private fun parseIpv6(raw: String): List<Int>? {
    val s = raw.substringBefore('%')
    val doubleColon = s.indexOf("::")
    // Must contain ':' and at most one "::".
    val malformed = !s.contains(':') || (doubleColon >= 0 && s.indexOf("::", doubleColon + 1) >= 0)
    if (malformed) return null
    val head = if (doubleColon >= 0) s.substring(0, doubleColon) else s
    val tail = if (doubleColon >= 0) s.substring(doubleColon + "::".length) else ""
    return parseHexGroups(head)?.let { headWords ->
        parseHexGroups(tail)?.let { tailWords -> combineIpv6Words(headWords, tailWords, doubleColon >= 0) }
    }
}

/**
 * Parse the colon-separated groups of one IPv6 half (before/after `::`) into 16-bit words. An empty
 * part yields no words; an empty group (e.g. a stray `:`) or any invalid group yields null.
 */
private fun parseHexGroups(part: String): List<Int>? {
    if (part.isEmpty()) return emptyList()
    val groups = part.split(':')
    return if (groups.any { it.isEmpty() }) {
        null
    } else {
        val parsed = groups.mapIndexed { idx, g -> parseIpv6Group(g, isLast = idx == groups.size - 1) }
        if (parsed.any { it == null }) null else parsed.filterNotNull().flatten()
    }
}

/**
 * Parse one IPv6 group into its 16-bit word(s): a hex group is one word; a dotted-quad in the last
 * group (e.g. `::ffff:1.2.3.4`) is two words. Null if the group is invalid.
 */
private fun parseIpv6Group(
    g: String,
    isLast: Boolean,
): List<Int>? =
    when {
        isLast && g.contains('.') ->
            parseIpv4(g)?.let { (a, b, c, d) -> listOf((a shl BITS_PER_BYTE) or b, (c shl BITS_PER_BYTE) or d) }
        g.length > MAX_HEX_GROUP_DIGITS || g.any { it !in HEX_DIGITS } -> null
        else -> listOf(g.toInt(HEX_RADIX))
    }

/**
 * Assemble the final 8 IPv6 words from the head/tail halves. When [compressed] (a `::` was present),
 * splice the missing zero-words between them; otherwise require exactly 8 words and no tail. Null if
 * the group count can't form a valid address.
 */
private fun combineIpv6Words(
    head: List<Int>,
    tail: List<Int>,
    compressed: Boolean,
): List<Int>? {
    if (!compressed) {
        return if (head.size == IPV6_WORD_COUNT && tail.isEmpty()) head else null
    }
    val zeros = IPV6_WORD_COUNT - head.size - tail.size
    return if (zeros < 0) null else head + List(zeros) { 0 } + tail
}
