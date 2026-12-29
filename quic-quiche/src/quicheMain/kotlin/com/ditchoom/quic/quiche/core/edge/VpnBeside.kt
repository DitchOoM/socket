@file:OptIn(ExperimentalAtomicApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.QuicBesideVpn
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkStands
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What one connection's watch knows of a VPN beside its network. */
internal sealed interface BesideWatch {
    /** Nobody watches the network: an accepted connection's. */
    data object None : BesideWatch
}

/** How the network one connection is on stands for it, and which VPN beside it was told last: each is told once, by whoever comes second of the two who [tell]. */
@Published
internal class VpnBeside : BesideWatch {
    private val standing = AtomicReference<Standing>(Standing.Open)

    /** Any thread: whether the connection lies beside a VPN now. */
    fun isThere(): Boolean = standing.load() is Standing.Beside

    /** The one who watches the network [on], which the connection is on: it stands as [now] says. */
    fun stands(
        on: ConnectionNetwork,
        now: NetworkStands,
    ) {
        while (true) {
            val was = standing.load()
            val next = was.after(on, now)
            if (next === was || standing.compareAndSet(was, next)) return
        }
    }

    /** Tells [watch] of the VPN the connection at [at] lies beside, if that was not told yet. Any thread. */
    fun tell(
        watch: Watch.On,
        at: Where.Link,
    ) {
        val now = standing.load()
        if (now is Standing.Untold && standing.compareAndSet(now, Standing.Told(now.on, now.vpn))) {
            watch.offer(QuicBesideVpn(now.on, now.vpn.vpn, at))
        }
    }

    private sealed interface Standing {
        data object Open : Standing

        /** The connection on the network [on] lies beside [vpn]. */
        sealed class Beside(
            val on: ConnectionNetwork,
            val vpn: NetworkStands.BesideVpn,
        ) : Standing

        class Untold(
            on: ConnectionNetwork,
            vpn: NetworkStands.BesideVpn,
        ) : Beside(on, vpn)

        class Told(
            on: ConnectionNetwork,
            vpn: NetworkStands.BesideVpn,
        ) : Beside(on, vpn)

        /** It was [beside] a VPN and is not now: the same one again is no news. */
        class Left(
            val beside: Beside,
        ) : Standing
    }

    private fun Standing.after(
        on: ConnectionNetwork,
        now: NetworkStands,
    ): Standing =
        when (now) {
            is NetworkStands.Yet, is NetworkStands.Ended ->
                when (this) {
                    is Standing.Beside -> Standing.Left(this)
                    is Standing.Left, is Standing.Open -> this
                }
            is NetworkStands.BesideVpn ->
                when (this) {
                    is Standing.Beside -> sameOr(on, now)
                    is Standing.Left -> beside.sameOr(on, now)
                    is Standing.Open -> Standing.Untold(on, now)
                }
        }

    /** This, when it is of the same VPN beside the same network. */
    private fun Standing.Beside.sameOr(
        network: ConnectionNetwork,
        now: NetworkStands.BesideVpn,
    ): Standing = if (vpn == now && on == network) this else Standing.Untold(network, now)
}
