package com.ditchoom.transport.network

import android.net.Network
import com.ditchoom.transport.NetworkLookup
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.networkResolver

/** One resolver for each of the networks in use: its limit of threads, and one lookup for callers that ask the same name at once, are the network's. */
private val lookups = LookupsOfNetworks()

/** `Network.getAllByName`: the network's own DNS servers, asked over that network. */
internal actual fun lookupOn(pin: NetworkPin): NetworkLookup =
    when (pin) {
        is NetworkPin.Handle ->
            lookups.on(pin.value) {
                NetworkLookup.On(
                    networkResolver { name ->
                        Network.fromNetworkHandle(pin.value).getAllByName(name)
                    },
                )
            }
        is NetworkPin.Interface, is NetworkPin.Kind -> NetworkLookup.OffChoice
    }
