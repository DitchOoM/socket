package com.ditchoom.transport.network

import com.ditchoom.transport.NetworkLookup
import com.ditchoom.transport.NetworkPin

internal actual fun lookupOn(pin: NetworkPin): NetworkLookup = NetworkLookup.OffChoice
