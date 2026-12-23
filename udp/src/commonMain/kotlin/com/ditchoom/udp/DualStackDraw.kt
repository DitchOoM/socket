package com.ditchoom.udp

/** What one draw of [drawDualStackPort] came to: the socket bound, or the port taken in the IPv6 table. */
internal sealed interface PortDraw<out T> {
    class Bound<out T>(
        val value: T,
    ) : PortDraw<T>

    data object Taken : PortDraw<Nothing>
}

/** How many ports an ephemeral dual-stack bind draws before it gives up: one policy, for every engine on Darwin. */
internal const val MAX_WILDCARD_DRAWS = 8

/**
 * The one draw policy for a dual-stack wildcard bind on Darwin, run by the native socket and engine and by Node's.
 *
 * [probe] takes the port from the IPv4 table and proves it free there only. The IPv6 table is
 * not asked until [bind] runs, and `[::]:P` is refused when `P` is held there (a `::1`-bound socket, an `IPV6_V6ONLY` one) or taken
 * between the probe's close and the bind. That is the one reason a redraw exists: for an ephemeral request ([requested] is 0) any port
 * both families agree on is correct, so a port the IPv6 table holds is drawn again, at most [MAX_WILDCARD_DRAWS] times in all, each
 * with a fresh probe. A port the caller named is never redrawn: it is the caller's to be refused. Nothing else retries: [probe] failing
 * for any reason, and [bind] refusing for any reason but [PortDraw.Taken], end the draw at once. After the last draw the result is
 * [PortDraw.Taken], and the caller raises its own typed refusal.
 */
internal inline fun <T> drawDualStackPort(
    requested: Int,
    probe: (requested: Int) -> Int,
    bind: (port: Int) -> PortDraw<T>,
): PortDraw<T> {
    repeat(if (requested == 0) MAX_WILDCARD_DRAWS else 1) {
        val drawn =
            try {
                bind(probe(requested))
            } catch (e: UdpBindException) {
                if (e.error !is UdpBindError.AddressInUse) throw e
                PortDraw.Taken
            }
        if (drawn is PortDraw.Bound) return drawn
    }
    return PortDraw.Taken
}
