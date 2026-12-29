package com.ditchoom.udp

import com.ditchoom.address.Dialed
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.PutOn
import com.ditchoom.transport.notPut
import java.nio.channels.DatagramChannel

/** Puts this unbound channel's socket on the network [pin] names, by this platform's call for it. */
internal expect fun DatagramChannel.putOnNetwork(pin: NetworkPin): PutOn

/** This channel on the network of [binding] before it binds or connects for [dialed], or a throw: it is never left on another. */
internal fun DatagramChannel.putOn(
    binding: NetworkBinding,
    dialed: Dialed,
) {
    when (binding) {
        NetworkBinding.DefaultRoute -> Unit
        is NetworkBinding.To ->
            when (val put = putOnNetwork(binding.pin)) {
                PutOn.TheNetwork -> Unit
                is PutOn.Refused -> throw notPut(dialed, put.why)
            }
    }
}
