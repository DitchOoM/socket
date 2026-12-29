package com.ditchoom.tcp.internal.seat

import com.ditchoom.address.Dialed
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.PutOn
import com.ditchoom.transport.notPut
import java.nio.channels.SocketChannel

/** Puts this unconnected channel's socket on the network [pin] names, by this platform's call for it; blocks for no network. */
internal expect fun SocketChannel.putOnNetwork(pin: NetworkPin): PutOn

/** This channel on the network of [binding] before it connects to [dialed], or a throw: it is never left on another. */
internal fun SocketChannel.putOn(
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
