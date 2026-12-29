package com.ditchoom.transport.network

import com.ditchoom.address.InterfaceKind
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkPin

/** Whether a network identity makes a [NetworkPin]. */
@InternalSocketApi
sealed interface Bindable {
    /** A socket can be put on the network by [pin], if it may ([AroundVpn][com.ditchoom.address.AroundVpn]). */
    class To(
        val pin: NetworkPin,
    ) : Bindable

    /** It cannot, for [reason]. */
    class Not(
        val reason: BindingRefusal,
    ) : Bindable
}

/** Why a network identity makes no [NetworkPin]. */
@InternalSocketApi
enum class BindingRefusal {
    /** The platform could not identify the network. */
    Unidentified,

    /** Only the kind of link is known, and this platform pins by link. */
    KindOnlyCannotPin,

    /** This kind of link (a tunnel, an unnamed link) is not one a pin names. */
    KindNotBindable,

    /** This platform pins no socket to a network. */
    PlatformCannotPin,

    /** The identity's handle is not one this platform's pin takes. */
    HandleOutOfRange,
}

/**
 * What names this network to a socket, or why nothing does. The network monitor makes identities and the
 * transport takes pins, so a datagram engine never depends on the monitor.
 */
@InternalSocketApi
fun NetworkId.pin(): Bindable = pinOn(bindingPlatform)

internal fun NetworkId.pinOn(platform: BindingPlatform): Bindable =
    when (platform) {
        BindingPlatform.None -> Bindable.Not(BindingRefusal.PlatformCannotPin)
        else ->
            when (this) {
                NetworkId.Unidentified -> Bindable.Not(BindingRefusal.Unidentified)
                is NetworkId.KindOnly ->
                    if (platform == BindingPlatform.Apple) {
                        kind.bindingKind()?.let { Bindable.To(NetworkPin.Kind(it)) } ?: Bindable.Not(BindingRefusal.KindNotBindable)
                    } else {
                        Bindable.Not(BindingRefusal.KindOnlyCannotPin)
                    }
                is NetworkId.Link ->
                    when (platform) {
                        BindingPlatform.Android -> Bindable.To(NetworkPin.Handle(handle))
                        // Network.framework puts a socket on a kind of interface; on one interface no engine of ours does.
                        BindingPlatform.Apple -> kind.bindingKind()?.let { Bindable.To(NetworkPin.Kind(it)) } ?: byIndex()
                        else -> byIndex()
                    }
            }
    }

private fun NetworkId.Link.byIndex(): Bindable =
    if (handle in 1..Int.MAX_VALUE) Bindable.To(NetworkPin.Interface(handle.toInt())) else Bindable.Not(BindingRefusal.HandleOutOfRange)

private fun NetworkKind.bindingKind(): InterfaceKind? =
    when (this) {
        NetworkKind.Wifi -> InterfaceKind.Wifi
        NetworkKind.Cellular -> InterfaceKind.Cellular
        NetworkKind.Ethernet -> InterfaceKind.Wired
        is NetworkKind.Vpn, is NetworkKind.Other -> null
    }
