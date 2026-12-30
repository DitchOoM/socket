@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalAddressApi::class)

package com.ditchoom.transport

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.CarriedBy
import com.ditchoom.address.Dialed
import com.ditchoom.address.InterfaceHolding
import com.ditchoom.address.InterfaceNamed
import com.ditchoom.address.InternalAddressApi
import com.ditchoom.address.NetworkMatch
import com.ditchoom.address.NetworkTraits
import com.ditchoom.io.within
import com.ditchoom.outcome.Value

/** Which networks a config's connections may use, and who knows the networks of this device: a choice without somebody who can make it cannot be written. */
@InternalSocketApi
sealed interface NetworkChoice {
    val allowed: AllowedNetworks

    /** Every network, as the system picks: nobody is asked. */
    data object Any : NetworkChoice {
        override val allowed: AllowedNetworks get() = AllowedNetworks.All
    }

    /** Only those that are [allowed], as [device] tells and judges them. */
    @Value
    class Of(
        override val allowed: AllowedNetworks,
        val device: DeviceNetworks,
    ) : NetworkChoice
}

/**
 * Who knows the networks of this device and judges a choice by them. An opener of sockets asks here and binds what it is told; it decides nothing itself.
 * `:transport-network` has the one that asks the device's monitor, and its `withNetworks` puts it in a config.
 */
@InternalSocketApi
interface DeviceNetworks {
    /**
     * The network a socket of [config] is put on, by its choice and by [around]; or why there is none. It waits for a network that has to be asked
     * for (mobile beside Wi-Fi), so the caller bounds it.
     */
    suspend fun take(
        config: TransportConfig,
        dialed: Dialed,
        around: AroundVpn,
    ): NetworkTaken
}

/** What a socket is put on ([DeviceNetworks.take]). */
@InternalSocketApi
sealed interface NetworkTaken {
    /** On nothing: every network is allowed, and the system routes it. */
    data object OfTheSystem : NetworkTaken

    /** On the network of [hold], which is the taker's to [NetworkHold.release]. */
    class On(
        val hold: NetworkHold,
    ) : NetworkTaken

    /** There is no allowed one, for [why]: no socket is opened. */
    @Value
    class Refused(
        val why: NetworkRefusal,
    ) : NetworkTaken
}

/** A network that a connection which cannot move is on, for as long as it lives. */
@InternalSocketApi
interface NetworkHold {
    val route: DialRoute.Over

    /** How a name is looked up for this network. */
    val lookup: NetworkLookup

    /** How the network stands for the connection by what the device says now. */
    fun now(): NetworkStands

    /** Waits until it stands otherwise than [than], and says how. */
    suspend fun changed(than: NetworkStands): NetworkStands

    /** The connection is over: what was asked of the system for it is given back. Once. */
    fun release()
}

/** What a network is to a connection that runs on it ([NetworkHold.now]). */
@InternalSocketApi
sealed interface NetworkStands {
    /** It carries it, and a new connection may be opened on it. */
    data object Yet : NetworkStands

    /**
     * It carries it, and lies beside a VPN that came up since, which the connection may not go around: what runs finishes there, and nothing new
     * begins. [number] tells one such VPN from the next where the system does.
     */
    @Value
    class BesideVpn(
        val vpn: VpnSeen,
        val number: Long,
    ) : NetworkStands

    @Value
    class Ended(
        val why: NetworkEnd,
    ) : NetworkStands
}

/** Where a name is looked up for a chosen network. */
@InternalSocketApi
sealed interface NetworkLookup {
    /** As the system does it, on a network it chooses: an observer is told ([LookedUpOffChoice]). */
    data object OffChoice : NetworkLookup

    /** On the network itself, by [resolver]. */
    class On(
        val resolver: NetworkResolver,
    ) : NetworkLookup
}

/** A resolver that asks on one network, the one a connection was put on: nothing of the name leaves over another. */
@InternalSocketApi
interface NetworkResolver : HostResolver

/** Why a connection could not stay on the network it was put on ([TransportFailure.Closed.NetworkLost]). */
enum class NetworkEnd(
    internal val description: String,
) {
    /** The device has left the network, or the system took it from this app. */
    Gone("it is gone"),
}

/** How sure it is that the network which came up beside a connection's own is a VPN ([RunsBesideVpn]). */
enum class VpnSeen {
    /** The system says that it is one. */
    IsOne,

    /** The system does not say what it is, as Apple's say of no VPN: it counts as one ([AroundVpn.Never]). */
    MayBeOne,
}

/** Which network a connection was on, in the words a choice of networks is written in. */
sealed interface ConnectionNetwork {
    /** One that [match] fits: its kind, its interface's name, or an address it held. */
    @Value
    class Known(
        val match: NetworkMatch,
    ) : ConnectionNetwork

    /** The system told nothing of it. */
    data object Untold : ConnectionNetwork
}

/** What names this network to a person: its interface, else its kind, else an address of it. */
@InternalSocketApi
fun NetworkTraits.asConnectionNetwork(): ConnectionNetwork {
    val name = named
    val by = carriedBy
    return when {
        name is InterfaceNamed.As -> ConnectionNetwork.Known(name.name)
        by is CarriedBy.Kinds -> ConnectionNetwork.Known(by.first)
        addresses.isNotEmpty() -> ConnectionNetwork.Known(InterfaceHolding(addresses.first()))
        else -> ConnectionNetwork.Untold
    }
}

/**
 * The network a dial of this config to [dialed] goes out by. This host itself is on none, and a config that allows every network asks nobody.
 * [around] is the protocol's own word on a VPN, below the app's.
 */
@InternalSocketApi
suspend fun TransportConfig.networkFor(
    dialed: Dialed,
    around: AroundVpn,
): NetworkTaken =
    when (val choice = networkChoice) {
        NetworkChoice.Any -> NetworkTaken.OfTheSystem
        is NetworkChoice.Of ->
            if (choice.allowed.toward(dialed) ==
                AllowedNetworks.All
            ) {
                NetworkTaken.OfTheSystem
            } else {
                choice.device.take(this, dialed, aroundVpnOr(around))
            }
    }

/** This config for a connection on the network of [hold]: a name is looked up there where the system can, unless the app has a resolver of its own. */
@InternalSocketApi
fun TransportConfig.on(hold: NetworkHold): TransportConfig =
    when (val lookup = hold.lookup) {
        NetworkLookup.OffChoice -> this
        is NetworkLookup.On ->
            when (nameResolution) {
                NameResolution.Platform -> withNameResolution(NameResolution.Via(lookup.resolver))
                is NameResolution.Via -> this
            }
    }

/** What a system answered that was asked to put a socket on a network. */
@InternalSocketApi
sealed interface PutOn {
    /** The socket sends and receives there and nowhere else. */
    data object TheNetwork : PutOn

    /** It is on none, for [why]: it is closed, never connected. */
    class Refused(
        val why: NetworkRefusal,
    ) : PutOn
}

/** The failure of a dial of [dialed] whose socket could not be put on its network, for [why]: nothing was sent. */
@InternalSocketApi
fun notPut(
    dialed: Dialed,
    why: NetworkRefusal,
): TransportException = TransportException(TransportFailure.Connect.NoAllowedNetwork(dialed, why))

/**
 * [networkFor], within this config's connect timeout: a network that has to be asked for (mobile) is waited for as long as a connect may take,
 * and one that came as the wait ended is given back.
 */
@InternalSocketApi
suspend fun TransportConfig.networkInTime(
    dialed: Dialed,
    around: AroundVpn,
): NetworkTaken {
    var got: NetworkTaken = NetworkTaken.Refused(NetworkRefusal.NoneIsHere)
    var handedOn = false
    try {
        val taken =
            clocks.monotonic.within<NetworkTaken>(connectTimeout, { NetworkTaken.Refused(NetworkRefusal.NoneIsHere) }) {
                networkFor(dialed, around).also { got = it }
            }
        handedOn = taken === got
        return taken
    } finally {
        val left = got
        if (!handedOn && left is NetworkTaken.On) left.hold.release()
    }
}
