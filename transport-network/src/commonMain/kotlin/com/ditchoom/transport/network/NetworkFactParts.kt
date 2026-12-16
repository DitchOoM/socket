@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkState
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.group
import com.ditchoom.sansio.put

/** [id] by its kind and number (`Wifi#1`); a network's own name is never read. */
private fun FactWriter.put(
    name: String,
    id: NetworkId,
) {
    when (id) {
        NetworkId.Unidentified -> put(name, Shown("Unidentified"))
        is NetworkId.KindOnly -> put(name, Shown(id.kind.toString()))
        is NetworkId.Link -> put(name, Shown("${id.kind}#${id.handle}"))
    }
}

/** [state] by its case, the network it names and what is known of the internet beyond it. */
internal fun FactWriter.put(
    name: String,
    state: NetworkState,
) {
    when (state) {
        NetworkState.Unknown -> put(name, Shown("Unknown"))
        NetworkState.Offline -> put(name, Shown("Offline"))
        is NetworkState.LinkLocal -> group(name, Shown("LinkLocal")) { put("network", state.id) }
        is NetworkState.Routable ->
            group(name, Shown("Routable")) {
                put("network", state.id)
                put("internet", Shown(state.internet.toString()))
            }
    }
}
