@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.IpAddress
import com.ditchoom.address.untranslated
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/** Whom a proxy counts as one: an IPv4 address, or the /64 a subscriber has of IPv6. An app that knows its users by name bounds them in its admission. */
@JvmInline
internal value class TunnelClient private constructor(
    private val net: IpAddress,
) {
    companion object {
        fun of(address: IpAddress): TunnelClient =
            when (val ip = address.untranslated().withoutZone()) {
                is IpAddress.V4 -> TunnelClient(ip)
                is IpAddress.V6 -> TunnelClient(IpAddress.V6(ip.hi, 0L))
            }
    }
}

/**
 * The tunnels of every connection of one proxy, by client: how many there are of each and in all, and the rates they share. A place is taken
 * by an ask the app admitted, before its target is looked up, and is not free again before [HELD_NANOS] have passed since it was taken: so the limit of what is open
 * at once is also the most a client can open in that time, and names and ports cannot be tried faster by closing each at once. Any thread calls.
 */
internal class TunnelLedger(
    private val limits: UdpTunnelLimits,
) {
    /**
     * What one client has: the tunnels of its [connections], and places it left that are free only [heldUntil] those moments. [rate] is all of
     * its connections', and [ofProxy] its part of the proxy's.
     */
    private class Account(
        val connections: Map<TunnelRateGate, OfConnection>,
        val heldUntil: List<Long>,
        val rate: TunnelRateGate,
        val ofProxy: RateShare,
    ) {
        val places: Int get() = connections.values.sumOf { it.open } + heldUntil.size

        fun with(
            connection: TunnelRateGate,
            has: OfConnection,
        ) = Account(connections + (connection to has), heldUntil, rate, ofProxy)
    }

    /** The [open] tunnels of one connection of a client's, and its part of that client's rate. */
    private class OfConnection(
        val open: Int,
        val ofClient: RateShare,
    )

    /** One taken place, of the connection whose rate is [connection], and what its datagrams count against beside that. */
    class Place(
        val client: TunnelClient,
        val takenAt: Long,
        val connection: TunnelRateGate,
        val ofClient: SharedRate,
        val ofProxy: SharedRate,
        val ways: Int,
    )

    /** What [enter] answered. */
    sealed interface Entry {
        class Entered(
            val place: Place,
        ) : Entry

        /** [whose] places are all taken. */
        class Full(
            val whose: UdpTunnelHolder,
        ) : Entry
    }

    private val accounts = AtomicReference<Map<TunnelClient, Account>>(emptyMap())

    /** The rate of all tunnels together. */
    private val rate = TunnelRateGate(limits.proxy.rate)

    /** The clients there is an account of. */
    val clients: Int get() = accounts.load().size

    /** Takes a place for [client] on the connection whose rate is [connection]: a tunnel or relay of so many [ways]. */
    fun enter(
        client: TunnelClient,
        connection: TunnelRateGate,
        ways: Int,
        now: Long,
    ): Entry {
        while (true) {
            val seen = accounts.load()
            val current = seen.at(now)
            val mine = current[client] ?: Account(emptyMap(), emptyList(), TunnelRateGate(limits.client.rate), RateShare.from(now))
            if (mine.places >= limits.client.tunnels) return Entry.Full(UdpTunnelHolder.Client)
            if (current.values.sumOf { it.places } >= limits.proxy.tunnels) return Entry.Full(UdpTunnelHolder.Proxy)
            val had = mine.connections[connection] ?: OfConnection(0, RateShare.from(now))
            val entered = current + (client to mine.with(connection, OfConnection(had.open + 1, had.ofClient)))
            if (!accounts.compareAndSet(seen, entered)) continue
            connection.shared(ways)
            if (had.open == 0) mine.rate.shared(1)
            if (mine.connections.isEmpty()) rate.shared(1)
            return Entry.Entered(
                Place(client, now, connection, SharedRate(mine.rate, had.ofClient), SharedRate(rate, mine.ofProxy), ways),
            )
        }
    }

    /** Gives [place] back, once. */
    fun leave(
        place: Place,
        now: Long,
    ) {
        while (true) {
            val seen = accounts.load()
            val mine = seen[place.client] ?: return
            val had = mine.connections[place.connection] ?: return
            val others = mine.connections - place.connection
            val connections = if (had.open == 1) others else others + (place.connection to OfConnection(had.open - 1, had.ofClient))
            val left = seen + (place.client to Account(connections, mine.heldUntil + (place.takenAt + HELD_NANOS), mine.rate, mine.ofProxy))
            if (!accounts.compareAndSet(seen, left.at(now))) continue
            place.connection.shared(-place.ways)
            if (had.open == 1) mine.rate.shared(-1)
            if (connections.isEmpty()) rate.shared(-1)
            return
        }
    }

    /** These accounts at [now]: places held long enough are free, and a client with none has no account. */
    private fun Map<TunnelClient, Account>.at(now: Long): Map<TunnelClient, Account> =
        mapValues { (_, account) -> Account(account.connections, account.heldUntil.filter { it > now }, account.rate, account.ofProxy) }
            .filterValues { it.places > 0 }

    private companion object {
        const val HELD_NANOS = 1_000_000_000L
    }
}
