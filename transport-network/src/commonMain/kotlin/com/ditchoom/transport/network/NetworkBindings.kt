package com.ditchoom.transport.network

import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.transport.BindingPlatform
import com.ditchoom.transport.InterfaceKind
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.bindingPlatform

/** Whether a network identity makes a [NetworkBinding]. */
@InternalSocketApi
sealed interface Bindable {
    /** The socket can ride the network by [binding]. */
    class To(
        val binding: NetworkBinding,
    ) : Bindable

    /** It cannot, for [reason]. */
    class Not(
        val reason: BindingRefusal,
    ) : Bindable
}

/** Why a network identity makes no [NetworkBinding]. */
@InternalSocketApi
enum class BindingRefusal {
    /** The platform could not identify the network. */
    Unidentified,

    /** Only the kind of link is known, and this platform pins by link. */
    KindOnlyCannotPin,

    /** This kind of link (a tunnel, an unnamed link) is not one a binding names. */
    KindNotBindable,

    /** This platform pins no socket to a network. */
    PlatformCannotPin,

    /** The identity's handle is not one this platform's binding takes. */
    HandleOutOfRange,
}

/**
 * The binding that puts a socket on this network, or why none does. The network monitor makes identities and the
 * transport makes bindings, so a datagram engine never depends on the monitor.
 */
@InternalSocketApi
fun NetworkId.binding(): Bindable = bindingOn(bindingPlatform)

@InternalSocketApi
fun NetworkId.bindingOn(platform: BindingPlatform): Bindable =
    when (platform) {
        BindingPlatform.None -> Bindable.Not(BindingRefusal.PlatformCannotPin)
        else ->
            when (this) {
                NetworkId.Unidentified -> Bindable.Not(BindingRefusal.Unidentified)
                is NetworkId.KindOnly ->
                    if (platform == BindingPlatform.Apple) {
                        kind.bindingKind()?.let { Bindable.To(NetworkBinding.Kind(it)) } ?: Bindable.Not(BindingRefusal.KindNotBindable)
                    } else {
                        Bindable.Not(BindingRefusal.KindOnlyCannotPin)
                    }
                is NetworkId.Link ->
                    when (platform) {
                        BindingPlatform.Android -> Bindable.To(NetworkBinding.Handle(handle))
                        else ->
                            if (handle in 1..Int.MAX_VALUE) {
                                Bindable.To(NetworkBinding.Interface(handle.toInt()))
                            } else {
                                Bindable.Not(BindingRefusal.HandleOutOfRange)
                            }
                    }
            }
    }

private fun NetworkKind.bindingKind(): InterfaceKind? =
    when (this) {
        NetworkKind.Wifi -> InterfaceKind.Wifi
        NetworkKind.Cellular -> InterfaceKind.Cellular
        NetworkKind.Ethernet -> InterfaceKind.Wired
        is NetworkKind.Vpn, is NetworkKind.Other -> null
    }
