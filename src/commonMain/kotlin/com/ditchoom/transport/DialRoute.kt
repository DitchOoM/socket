@file:MustUseReturnValues
@file:OptIn(InternalAddressApi::class)

package com.ditchoom.transport

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.InternalAddressApi
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpKind
import com.ditchoom.address.NetworkTraits
import com.ditchoom.address.NetworkVerdict
import com.ditchoom.address.kind
import com.ditchoom.address.verdictOn
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value

/** Why a dial that may use only some networks got none ([TransportFailure.Connect.NoAllowedNetwork]). */
enum class NetworkRefusal(
    val description: String,
) {
    /** None of the networks this device has now is allowed. One may come: dial again when the network changes. */
    NoneIsHere("this device has none of them now"),

    /** The choice goes by a kind of network, and this system does not say of which kind its networks are. Choose by name or address. */
    KindUntold("this system does not tell what kind its networks are"),

    /** The choice goes by an interface's name, and this system does not say which network is on which interface. Choose by kind or address. */
    NameUntold("this system does not tell the interface names of its networks"),

    /** No socket can be put on a network of the caller's choice here. */
    CannotChoose("no socket can be put on a chosen network here"),

    /** The system did not let this app ask for the network: on Android its manifest lacks `CHANGE_NETWORK_STATE`, or it holds too many requests. */
    NotPermitted("the system did not let this app ask for it"),

    /** The network that is allowed is beside a VPN, and the connection may not go around one ([TransportConfig.withAroundVpn]). It may once the VPN is off. */
    BesideVpn("a VPN is up, and this connection may not go around it"),
}

/** One network of this device: what it is, what names it to the system, and what it is to the others while it is the default one ([asDefault]). */
@InternalSocketApi
@Value
class NetworkHere(
    val traits: NetworkTraits,
    val pin: NetworkPin,
    val asDefault: DefaultIs,
)

/** The networks an opener can put a socket on. */
@InternalSocketApi
sealed interface NetworksHere {
    /** [networks], the system's default one first; empty without a network. */
    @Value
    class Told(
        val networks: List<NetworkHere>,
    ) : NetworksHere

    /** The opener puts no socket on a network of the caller's choice. */
    data object CannotChoose : NetworksHere
}

/** The network one dial goes out by, as [routeAmong] chose it. */
@InternalSocketApi
sealed interface DialRoute {
    /** What puts a socket on it. */
    val binding: NetworkBinding

    /** Every network is allowed: the system picks. */
    data object OfTheSystem : DialRoute {
        override val binding: NetworkBinding get() = NetworkBinding.DefaultRoute
    }

    /** The socket has to be put on [network] before it connects. */
    @Value
    class Over internal constructor(
        val network: NetworkHere,
        override val binding: NetworkBinding,
    ) : DialRoute
}

/** The way over [network], where [beside] says that a socket may be put on it. */
@InternalSocketApi
fun wayOver(
    network: NetworkHere,
    beside: BesideDefault.May,
): DialRoute.Over = DialRoute.Over(network, beside.on(network.pin))

/** What a choice of networks answers a dial ([routeAmong]). */
@InternalSocketApi
sealed interface RouteAnswer {
    /** Open the socket on [route]. */
    class By(
        val route: DialRoute,
    ) : RouteAnswer

    /** Open none. */
    class Refused(
        val failure: TransportFailure.Connect.NoAllowedNetwork,
    ) : RouteAnswer
}

/** This choice as a dial to [dialed] has it: this host itself (a loopback address or `localhost`), which no network carries, is always reached. */
@InternalSocketApi
fun AllowedNetworks.toward(dialed: Dialed): AllowedNetworks = if (dialed.isThisHost()) AllowedNetworks.All else this

/**
 * The network a dial to [dialed] takes among those [here] tells, by this choice: the first that is allowed, or a refusal. [here] is not asked
 * when every network is allowed. [around] is the protocol's word, or the app's ([TransportConfig.aroundVpnOr]), on a network beside a VPN.
 */
@InternalSocketApi
inline fun AllowedNetworks.routeAmong(
    dialed: Dialed,
    around: AroundVpn,
    here: () -> NetworksHere,
): RouteAnswer {
    val allowed = toward(dialed)
    return if (allowed == AllowedNetworks.All) RouteAnswer.By(DialRoute.OfTheSystem) else allowed.firstOf(here(), dialed, around)
}

/** The first network of [here] that this choice allows a dial to [dialed], or a refusal. One beside a VPN counts only as [around] says. */
@InternalSocketApi
fun AllowedNetworks.firstOf(
    here: NetworksHere,
    dialed: Dialed,
    around: AroundVpn,
): RouteAnswer =
    when (here) {
        is NetworksHere.CannotChoose -> refused(dialed, NetworkRefusal.CannotChoose)
        is NetworksHere.Told -> {
            val verdicts = here.networks.map { verdictOn(it.traits) }
            var why = refusalOf(verdicts)
            here.networks.forEachIndexed { i, network ->
                if (verdicts[i] == NetworkVerdict.Allowed) {
                    when (val beside = around.beside(if (i == 0) DefaultIs.ThisNetwork else here.networks[0].asDefault)) {
                        is BesideDefault.May -> return RouteAnswer.By(wayOver(network, beside))
                        is BesideDefault.No -> why = beside.why
                    }
                }
            }
            refused(dialed, why)
        }
    }

private fun refused(
    dialed: Dialed,
    why: NetworkRefusal,
) = RouteAnswer.Refused(TransportFailure.Connect.NoAllowedNetwork(dialed, why))

/** Why no network of [verdicts], none of which is allowed, is taken: what is not known of one of them, else that there is none. */
@InternalSocketApi
fun refusalOf(verdicts: List<NetworkVerdict>): NetworkRefusal =
    when {
        NetworkVerdict.KindUntold in verdicts -> NetworkRefusal.KindUntold
        NetworkVerdict.NameUntold in verdicts -> NetworkRefusal.NameUntold
        else -> NetworkRefusal.NoneIsHere
    }

/** Whether this names the host the program runs on, which no network carries. */
private fun Dialed.isThisHost(): Boolean =
    when (this) {
        is Dialed.Endpoint -> address.ip.isThisHost()
        is Dialed.Target ->
            when (val to = dial) {
                is Dial.Endpoints -> to.all.all { it.ip.isThisHost() }
                is Dial.HostPort ->
                    when (val host = to.host) {
                        is Host.Literal -> host.address.isThisHost()
                        is Host.Name -> host == Host.Localhost
                    }
            }
    }

// Not `kind` alone: `64:ff9b::127.0.0.1` and `2002:7f00:1::` are of the kind of what they stand for, and leave this host to be translated.
private fun IpAddress.isThisHost(): Boolean =
    when (this) {
        is IpAddress.V4 -> kind == IpKind.Loopback
        is IpAddress.V6 -> kind == IpKind.Loopback && hi == 0L
    }

/**
 * Refuses a listener, a multicast channel and a datagram link where this config names the networks it may use: each is reached where it is bound, and
 * answers whoever asks.
 */
@InternalSocketApi
fun TransportConfig.mayBind(at: BindTo): Outcome<Unit, Failure> =
    if (networks ==
        AllowedNetworks.All
    ) {
        Outcome.ok(Unit)
    } else {
        Outcome.failed(NotBound(at, TransportFailure.Listen.ChoosesNoNetwork(networks)))
    }
