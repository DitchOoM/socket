package com.ditchoom.tcp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dialed
import com.ditchoom.io.Clocks
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkHold
import com.ditchoom.transport.NetworkLookup
import com.ditchoom.transport.NetworkStands
import com.ditchoom.transport.NetworkTaken
import com.ditchoom.transport.NetworksHere
import com.ditchoom.transport.RouteAnswer
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.routeAmong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.awaitCancellation

/**
 * Where a connect and a bind get their sockets, in place of the operating system: a [Reach.Through] sets one.
 * A test's network (`:testkit`'s `FakeNetwork`) answers with sockets whose peers are other sockets in the same
 * process, so an app's client and server run together with no real sockets. Only the opens of `:testkit` read it.
 */
@OptIn(com.ditchoom.io.InternalIoApi::class)
@InternalSocketApi
interface SocketNetwork {
    /** The socket a connect with [config] opens, not yet connected, which goes out by [route]. */
    fun allocateClient(
        config: TcpConfig,
        route: DialRoute,
    ): TcpClientConnection

    /** The networks [allocateClient] can put a socket on, asked anew for each dial that may not use all of them. */
    fun networksHere(): NetworksHere = NetworksHere.CannotChoose

    /** What this network says now of a socket that went out by [route] and may go around a VPN as [around] says: [networksHere] tells. */
    fun stands(
        route: DialRoute.Over,
        around: AroundVpn,
    ): NetworkStands = NetworkStands.Yet

    /** Waits until [stands] says otherwise than [than], and answers that. */
    suspend fun changed(
        route: DialRoute.Over,
        around: AroundVpn,
        than: NetworkStands,
    ): NetworkStands = awaitCancellation()

    /** The network a dial to [dialed] takes among [networksHere], by the choice of [config]. */
    suspend fun take(
        config: TransportConfig,
        dialed: Dialed,
        around: AroundVpn,
    ): NetworkTaken =
        when (val answer = config.networks.routeAmong(dialed, around) { networksHere() }) {
            is RouteAnswer.Refused -> NetworkTaken.Refused(answer.failure.why)
            is RouteAnswer.By ->
                when (val route = answer.route) {
                    DialRoute.OfTheSystem -> NetworkTaken.OfTheSystem
                    is DialRoute.Over -> NetworkTaken.On(HeldHere(this, route, around))
                }
        }

    /** The server a bind with [config] binds, not yet bound. */
    fun allocateServer(config: TcpConfig): PlatformTcpListener

    /** What the facts of a config using this network show, given what [chosen] it had: a real network keeps it, a simulation shows everything. */
    @ExperimentalSansIoApi
    fun disclosure(chosen: Disclosure): Disclosure = chosen

    /** The time everything made through this network runs on: the process's, or a simulation's ([NetworkTime.Simulated]). */
    fun time(): NetworkTime = NetworkTime.Process
}

/** A network of [network]'s that a connection is on; nothing was asked for, so nothing is given back. */
private class HeldHere(
    private val network: SocketNetwork,
    override val route: DialRoute.Over,
    private val around: AroundVpn,
) : NetworkHold {
    override val lookup: NetworkLookup get() = NetworkLookup.OffChoice

    override fun now(): NetworkStands = network.stands(route, around)

    override suspend fun changed(than: NetworkStands): NetworkStands = network.changed(route, around, than)

    override fun release() = Unit
}

/** Whose time and threads a [SocketNetwork]'s sockets, owners and clients run on. */
@InternalSocketApi
sealed interface NetworkTime {
    /** The process's clocks and threads: what a config without a simulated network has. */
    data object Process : NetworkTime

    /** A test's virtual [clocks], and the [dispatcher] its test steps: the deadlines of a socket pass when the test advances them, and nobody waits. */
    @Value
    class Simulated(
        val clocks: Clocks,
        val dispatcher: CoroutineDispatcher,
    ) : NetworkTime
}
