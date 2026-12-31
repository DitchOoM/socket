@file:OptIn(InternalSocketApi::class, com.ditchoom.io.InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.io.LinkFailures
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkChoice
import com.ditchoom.transport.NetworkHold
import com.ditchoom.transport.NetworkTaken
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OnNetwork
import com.ditchoom.transport.SocketReads
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.networkInTime
import com.ditchoom.transport.on
import kotlin.time.Duration.Companion.nanoseconds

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
 * Opens a connection to [to] on a network this config allows, over the operating system's sockets or [reach]'s network's; or says why there is
 * none, a throw as [why] does. Every dial opens here, so none goes out without its choice of networks having been asked, and one that was put on a network ends with
 * it ([OnNetwork.watchOn]).
 */
internal suspend fun TcpConfig.dialed(
    reach: Reach,
    to: Dial,
    why: (Throwable) -> Failure,
): Outcome<TcpConnection, Failure> {
    val dialed = Dialed.Target(to)
    // The common dial: nobody is asked, and nothing is made for it.
    if (transport.networkChoice === NetworkChoice.Any) return allocated(reach, DialRoute.OfTheSystem).opened(to, why)
    val clock = transport.clocks.monotonic
    val asked = clock.now()
    val taken =
        when (reach) {
            Reach.Os -> transport.networkInTime(dialed, TCP_AROUND_VPN)
            is Reach.Through -> reach.network.take(transport, dialed, transport.aroundVpnOr(TCP_AROUND_VPN))
        }
    return when (taken) {
        NetworkTaken.OfTheSystem -> allocated(reach, DialRoute.OfTheSystem).opened(to, why)
        is NetworkTaken.Refused -> Outcome.failed(NotOpened(TransportFailure.Connect.NoAllowedNetwork(dialed, taken.why), dialed))
        is NetworkTaken.On -> {
            // One connect timeout holds for both: the wait for the network, and the connect over it.
            val left = connectTimeout - (clock.now().raw - asked.raw).nanoseconds
            withTransport(transport.on(taken.hold).withConnectTimeout(left.coerceAtLeast(1.nanoseconds)))
                .openedOn(reach, taken.hold, to, why)
        }
    }
}

private fun TcpConfig.allocated(
    reach: Reach,
    route: DialRoute,
): TcpClientConnection =
    when (reach) {
        Reach.Os -> TcpConnection.allocate(this, route.binding)
        is Reach.Through -> reach.network.allocateClient(this, route)
    }

/** A connection to [to] on the network of [hold], which is given back when the connection ends, or now when there is none. */
private suspend fun TcpConfig.openedOn(
    reach: Reach,
    hold: NetworkHold,
    to: Dial,
    why: (Throwable) -> Failure,
): Outcome<TcpConnection, Failure> {
    val on = OnNetwork(hold)
    var opened = false
    try {
        val client = allocated(reach, hold.route)
        val reads = client.scopedReads as SocketReads
        reads.putOn(on)
        return client.opened(to, why).also { outcome ->
            outcome.fold({
                opened = true
                on.watchOn(transport.endWork, reads::besideVpn) { client.abort() }
            }) { }
        }
    } finally {
        if (!opened) on.over(LinkFailures.weClosed)
    }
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
