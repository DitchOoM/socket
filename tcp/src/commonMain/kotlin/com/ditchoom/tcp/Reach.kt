@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworksHere
import com.ditchoom.transport.RouteAnswer
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.routeAmong

/**
 * Where a connect and a bind get their sockets: the operating system ([Os]), or a test's [SocketNetwork] ([Through]) such as
 * `:testkit`'s `FakeNetwork`. The public verbs always use [Os]; `:testkit` reaches the others.
 */
@InternalSocketApi
sealed interface Reach {
    /** The operating system's sockets. */
    data object Os : Reach

    /** Sockets of [network], not the operating system's. */
    @Value
    class Through(
        val network: SocketNetwork,
    ) : Reach
}

/** TCP's own word on a VPN, and so that of HTTP/1.1, HTTP/2 and all that runs over it: no socket goes around one unless the app says so. */
private val TCP_AROUND_VPN: AroundVpn = AroundVpn.Never

/**
 * The client socket a connect to [to] opens, the operating system's or [reach]'s network's, on a network this config allows; or why there is
 * none. Every dial gets its socket here, so none goes out without its choice of networks having been asked.
 */
internal fun TcpConfig.allocateClient(
    reach: Reach,
    to: Dial,
): Outcome<TcpClientConnection> {
    val dialed = Dialed.Target(to)
    val around = transport.aroundVpnOr(TCP_AROUND_VPN)
    return when (reach) {
        Reach.Os -> transport.networks.routeAmong(dialed, around) { NetworksHere.CannotChoose }.opening { TcpConnection.allocate(this) }
        is Reach.Through ->
            transport.networks
                .routeAmong(
                    dialed,
                    around,
                ) { reach.network.networksHere() }
                .opening { reach.network.allocateClient(this, it) }
    }
}

private inline fun RouteAnswer.opening(open: (DialRoute) -> TcpClientConnection): Outcome<TcpClientConnection> =
    when (this) {
        is RouteAnswer.By -> Outcome.ok(open(route))
        is RouteAnswer.Refused -> Outcome.failed(Unreachable(failure, failure.dialed))
    }

/** The server socket this bind opens: the operating system's, or [reach]'s network's. */
internal fun TcpConfig.allocateServer(reach: Reach): PlatformTcpListener =
    when (reach) {
        Reach.Os -> PlatformTcpListener.allocate(this)
        is Reach.Through -> reach.network.allocateServer(this)
    }

/**
 * [config] as a connect or bind through [reach] tells its facts and keeps its time: a simulated network shows everything and
 * gives its clocks and its dispatcher, a real one keeps what [config] chose.
 */
@OptIn(ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)
internal fun disclosedThrough(
    reach: Reach,
    config: TransportConfig,
): TransportConfig =
    when (reach) {
        Reach.Os -> config
        is Reach.Through -> {
            val shown = reach.network.disclosure(config.disclosure)
            val disclosed = if (shown == config.disclosure) config else config.withDisclosure(shown)
            when (val time = reach.network.time()) {
                NetworkTime.Process -> disclosed
                is NetworkTime.Simulated -> disclosed.withClocks(time.clocks).withEndWork(time.dispatcher)
            }
        }
    }
