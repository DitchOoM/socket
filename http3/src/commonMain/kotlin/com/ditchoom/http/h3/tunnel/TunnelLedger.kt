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
    /** What one client has: [open] tunnels, and places it left that are free only [heldUntil] those moments. */
    private class Account(
        val open: Int,
        val heldUntil: List<Long>,
        val rate: TunnelRateGate,
    ) {
        val places: Int get() = open + heldUntil.size
    }

    /** One taken place: [rate] is its client's. */
    class Place(
        val client: TunnelClient,
        val takenAt: Long,
        val rate: TunnelRateGate,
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
    val rate = TunnelRateGate(limits.proxy.rate)

    /** The clients there is an account of. */
    val clients: Int get() = accounts.load().size

    fun enter(
        client: TunnelClient,
        now: Long,
    ): Entry {
        while (true) {
            val seen = accounts.load()
            val current = seen.at(now)
            val mine = current[client] ?: Account(0, emptyList(), TunnelRateGate(limits.client.rate))
            if (mine.places >= limits.client.tunnels) return Entry.Full(UdpTunnelHolder.Client)
            if (current.values.sumOf { it.places } >= limits.proxy.tunnels) return Entry.Full(UdpTunnelHolder.Proxy)
            val entered = current + (client to Account(mine.open + 1, mine.heldUntil, mine.rate))
            if (accounts.compareAndSet(seen, entered)) return Entry.Entered(Place(client, now, mine.rate))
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
            val left = seen + (place.client to Account(mine.open - 1, mine.heldUntil + (place.takenAt + HELD_NANOS), mine.rate))
            if (accounts.compareAndSet(seen, left.at(now))) return
        }
    }

    /** These accounts at [now]: places held long enough are free, and a client with none has no account. */
    private fun Map<TunnelClient, Account>.at(now: Long): Map<TunnelClient, Account> =
        mapValues { (_, account) -> Account(account.open, account.heldUntil.filter { it > now }, account.rate) }
            .filterValues { it.places > 0 }

    private companion object {
        const val HELD_NANOS = 1_000_000_000L
    }
}
