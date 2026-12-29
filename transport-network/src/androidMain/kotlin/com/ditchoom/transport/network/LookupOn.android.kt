package com.ditchoom.transport.network

import android.net.Network
import com.ditchoom.transport.NetworkLookup
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.networkResolver

/** `Network.getAllByName`: the network's own DNS servers, asked over that network. */
internal actual fun lookupOn(pin: NetworkPin): NetworkLookup =
    when (pin) {
        is NetworkPin.Handle -> NetworkLookup.On(networkResolver(Network.fromNetworkHandle(pin.value)::getAllByName))
        is NetworkPin.Interface, is NetworkPin.Kind -> NetworkLookup.OffChoice
    }
