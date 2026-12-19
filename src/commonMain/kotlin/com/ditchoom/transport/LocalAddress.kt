package com.ditchoom.transport

import com.ditchoom.address.SocketAddress
import kotlin.jvm.JvmInline

/**
 * A maybe-known local IP endpoint — the typed absent state that replaces `SocketAddress?` on the
 * read side. Two uses:
 * - per-datagram `Datagram.localAddress`: which local IP received the packet (IP_PKTINFO), absent when
 *   the platform cannot report it (`DatagramCapabilities.localAddressReceive`, §7.2);
 * - per-endpoint `ConnectedDatagramSource.localAddress`: absent when the transport does not surface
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
@ExperimentalDatagramApi
@JvmInline
value class LocalAddress private constructor(
    private val ref: SocketAddress?,
) {
    /** Whether the local address is known. */
    val isKnown: Boolean get() = ref != null

    /** The known local address, or `null` — the single explicit escape hatch to nullable-land. */
    fun orNull(): SocketAddress? = ref

    /** [known] with the address when it is known, [unknown] otherwise. */
    fun <R> fold(
        known: (SocketAddress) -> R,
        unknown: () -> R,
    ): R = if (ref == null) unknown() else known(ref)

    @ExperimentalDatagramApi
    companion object {
        /** The local address is not known / not surfaced — the §7.2 typed absent state. */
        val Unknown: LocalAddress = LocalAddress(null)

        /** A known local address. */
        fun of(address: SocketAddress): LocalAddress = LocalAddress(address)
    }
}
