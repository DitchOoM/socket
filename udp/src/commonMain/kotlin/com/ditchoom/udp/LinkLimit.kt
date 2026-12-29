@file:OptIn(InternalIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

private const val IPV4_UDP_HEADER = 28
private const val IPV6_UDP_HEADER = 48
private const val MAX_UDP_PAYLOAD = 65_507

/** The host's interface table as one read of it gave it: the MTU of the interface each local address is on. */
internal class InterfaceMtus {
    private val limits = HashMap<PeerKey, PayloadLimit>()

    /** An address that is on two interfaces (link-local ones may be) has the smaller limit of the two. */
    fun put(
        address: PeerKey,
        mtu: Int,
    ) {
        val header = if (address.family == PeerFamily.V6) IPV6_UDP_HEADER else IPV4_UDP_HEADER
        if (mtu <= header) return
        val limit = PayloadLimit.of(minOf(mtu - header, MAX_UDP_PAYLOAD))
        val key = address.hostOnly()
        limits[key] = limits[key]?.steppedDownTo(limit) ?: limit
    }

    operator fun contains(address: PeerKey): Boolean = address.hostOnly() in limits

    fun of(address: PeerKey): PayloadLimit = limits[address.hostOnly()] ?: PayloadLimit.Unknown

    private fun PeerKey.hostOnly(): PeerKey = if (family == PeerFamily.V4) PeerKey.v4(0, lo) else PeerKey.v6(0, hi, lo)
}

/**
 * What the links of an engine know of the host's interfaces: one read of the table, made when a link first asks and shared by every other
 * that asks before something changed. The first asker reads, the ones that come meanwhile wait for that read. Any thread.
 *
 * It is read again after a [Table] was found out of date, once however many links find it so: a link re-opened, an address was not in it, the
 * system refused what it allows, or the network is said to have changed ([changed]).
 */
internal class InterfaceLimits(
    private val read: () -> InterfaceMtus,
) {
    internal class Table(
        read: () -> InterfaceMtus,
    ) {
        val mtus: InterfaceMtus by lazy(read)
    }

    private val latest = AtomicReference(Table(read))

    /** The table as it is now, read or not. */
    fun table(): Table = latest.load()

    /** A table read after [old] was: the one another caller asked for already, or a new one. */
    fun after(old: Table): Table {
        latest.compareAndSet(old, Table(read)).let { }
        return latest.load()
    }

    fun changed() {
        after(table())
    }
}

/**
 * One link's payload limit, asked of [shared] when the link's owner first wants it and not when the link opens: most never do (QUIC
 * measures its path itself), and the JDK takes milliseconds to read the table, a hundred of them on a busy host. One thread at a time.
 */
internal class LinkLimit(
    private val shared: InterfaceLimits,
) {
    private sealed interface Known {
        data object NotAsked : Known

        class Limit(
            val limit: PayloadLimit,
        ) : Known
    }

    private var known: Known = Known.NotAsked
    private var table = shared.table()

    /** The limit of a link bound to [local]; unknown for a wildcard, which is on every interface, and for an address no interface has. */
    fun of(local: PeerKey): PayloadLimit =
        when (val now = known) {
            is Known.Limit -> now.limit
            Known.NotAsked -> lookedUp(local).also { known = Known.Limit(it) }
        }

    private fun lookedUp(local: PeerKey): PayloadLimit {
        if (local.family == PeerFamily.Unknown || (local.hi == 0L && local.lo == 0L)) return PayloadLimit.Unknown
        if (local !in table.mtus) table = shared.after(table)
        return table.mtus.of(local)
    }

    /**
     * The system refused [attempted] bytes as too large: the limit that explains it. When the one known does not, the table is out of date and
     * is read again, and the link's limit falls to what it says now: within one path it never rises.
     */
    fun refused(
        local: PeerKey,
        attempted: Int,
    ): PayloadLimit {
        val held = of(local)
        if (held.fold(known = { attempted > it.inWholeBytes }, unknown = { false })) return held
        table = shared.after(table)
        val now = lookedUp(local)
        known = Known.Limit(held.steppedDownTo(now))
        return now
    }

    /** Another socket on another path: what was known is of the old one. */
    fun reopened() {
        table = shared.after(table)
        known = Known.NotAsked
    }
}
