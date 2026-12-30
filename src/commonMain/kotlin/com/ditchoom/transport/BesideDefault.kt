package com.ditchoom.transport

import com.ditchoom.address.AroundVpn
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.EngineApi

/** What the system's default network is, to a socket that shall be put on a network. */
@EngineApi
enum class DefaultIs {
    /** The very network the socket is put on. */
    ThisNetwork,

    /** Another one, known to be no VPN; or there is none. */
    NoVpn,

    /** A VPN. */
    Vpn,

    /** One of which the system does not say what it is: it may be a VPN. */
    Untold,
}

/** Whether a socket may be put on a network beside the default one ([beside]). */
@EngineApi
sealed interface BesideDefault {
    /** It may. Only [beside] makes one, and only this puts a socket on a network. */
    @EngineApi
    class May internal constructor() : BesideDefault {
        /** What puts a socket on the network [pin] names. */
        fun on(pin: NetworkPin): NetworkBinding = NetworkBinding.To(pin)
    }

    /** It may not, for [why]. */
    @EngineApi
    @Value
    class No internal constructor(
        val why: NetworkRefusal,
    ) : BesideDefault
}

/**
 * How a network stands for a connection that runs on it, while the default network is what [default] says, by its number [number]: beside one it may not go around it carries
 * the connection on, and no other. The same answer as a dial gets ([beside]), for what runs already.
 */
@InternalSocketApi
fun AroundVpn.standsBeside(
    default: DefaultIs,
    number: Long,
): NetworkStands =
    when (beside(default)) {
        is BesideDefault.May -> NetworkStands.Yet
        is BesideDefault.No -> NetworkStands.BesideVpn(if (default == DefaultIs.Vpn) VpnSeen.IsOne else VpnSeen.MayBeOne, number)
    }

/**
 * Whether a socket may be put on a network while the default network is what [default] says: the one place that decides whether anything goes
 * around a VPN. The protocol says [AroundVpn], from its config: `config.aroundVpnOr(AroundVpn.Never)`.
 */
@EngineApi
fun AroundVpn.beside(default: DefaultIs): BesideDefault =
    when (default) {
        DefaultIs.ThisNetwork, DefaultIs.NoVpn -> BesideDefault.May()
        DefaultIs.Vpn, DefaultIs.Untold ->
            when (this) {
                AroundVpn.Allowed -> BesideDefault.May()
                AroundVpn.Never -> BesideDefault.No(NetworkRefusal.BesideVpn)
            }
    }
