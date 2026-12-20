package com.ditchoom.io.datagram

import com.ditchoom.address.SocketAddress
import com.ditchoom.io.ExperimentalIoApi
import kotlin.jvm.JvmInline

/**
 * A maybe-known local IP endpoint — the typed absent state that replaces `SocketAddress?` on the
 * read side. Two uses:
 * - per-datagram `Datagram.localAddress`: which local IP received the packet (IP_PKTINFO), absent when
 *   the platform cannot report it (`DatagramCapabilities.localAddressReceive`, §7.2);
 * - per-endpoint `OnePeerDatagramChannel.localAddress` in udp: absent when the transport does not surface
 *   its local UDP endpoint at all (a QUIC datagram flow).
 *
 * Zero-alloc by construction: `@JvmInline` over the nullable reference, stored as a bare
 * `SocketAddress` reference field. Never use `LocalAddress?` or a generic position — that boxes
 * (nullable-of-value-class-over-nullable-underlying cannot stay flat). One more boxing position is
 * easy to miss: the **default-arguments bridge** of a constructor that defaults a `LocalAddress`
 * parameter routes it through a transient box (HopLimit's `Int` underlying stays flat there;
 * a nullable underlying cannot). HotSpot's escape analysis eliminates it, but JS and Native make no
 * such promise — so hot-path `Datagram` constructions pass every argument explicitly rather than
 * leaning on defaults.
 */
@ExperimentalIoApi
@JvmInline
value class LocalAddress private constructor(
    @PublishedApi internal val ref: SocketAddress?,
) {
    /**
     * [known] with the address when it is known, [unknown] otherwise: the one way out, exhaustive by construction (there is
     * no nullable to forget a branch on). Inline, so neither lambda is allocated.
     */
    inline fun <R> fold(
        known: (SocketAddress) -> R,
        unknown: () -> R,
    ): R {
        val address = ref
        return if (address == null) unknown() else known(address)
    }

    @ExperimentalIoApi
    companion object {
        /** The local address is not known / not surfaced — the §7.2 typed absent state. */
        val Unknown: LocalAddress = LocalAddress(null)

        /** A known local address. */
        fun of(address: SocketAddress): LocalAddress = LocalAddress(address)
    }
}
