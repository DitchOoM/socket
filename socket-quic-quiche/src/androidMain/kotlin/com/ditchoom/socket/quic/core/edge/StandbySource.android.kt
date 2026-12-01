package com.ditchoom.socket.quic.core.edge

import android.net.Network
import com.ditchoom.socket.CellularStandby
import com.ditchoom.socket.CellularStandbyHold
import com.ditchoom.socket.CellularStandbyState
import com.ditchoom.socket.canRouteOffLink
import com.ditchoom.socket.networkId
import com.ditchoom.socket.quic.core.ready.NetStack
import com.ditchoom.socket.quic.core.ready.netStackOfThisRuntime
import com.ditchoom.socket.quic.core.udp.PinHandle
import com.ditchoom.socket.quic.core.udp.Pinning
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.Thrown
import com.ditchoom.socket.transport.NetworkId
import kotlinx.coroutines.flow.Flow
import java.io.IOException

/**
 * Android holds cellular data attached through the process's one [CellularStandby] (a `ConnectivityManager.requestNetwork`
 * for cellular + `INTERNET`), and pins a JDK channel to the network it attaches with `Network.bindSocket`. On the native
 * stack qnet opens and connects a socket in one call, so nothing can be pinned and no standby link is held.
 */
internal actual val standbySourceOfThisRuntime: StandbySource by lazy {
    when (netStackOfThisRuntime) {
        is NetStack.Jdk -> StandbySource.Holdable { CellularHold(CellularStandby.processDefault().hold()) }
        is NetStack.Native -> StandbySource.None
    }
}

/** One connection's [CellularStandbyHold]. */
private class CellularHold(
    private val hold: CellularStandbyHold,
) : StandbyHold {
    override val changes: Flow<Any> = hold.state

    /** A network the platform attached that traffic crosses and that can be named; nothing else is moved onto. */
    override fun now(): StandbyNow =
        when (val state = hold.state.value) {
            is CellularStandbyState.Attached ->
                if (state.link.canRouteOffLink && state.link.networkId != NetworkId.Unidentified) {
                    StandbyNow.Attached(SocketPin.Network(state.link.networkId, pinTo(state.network)))
                } else {
                    StandbyNow.Unattached
                }
            CellularStandbyState.Released, is CellularStandbyState.Requesting, is CellularStandbyState.Refused -> StandbyNow.Unattached
        }

    override fun release() = hold.close()
}

/** Pins a channel's socket to [network] before it binds; a refusal leaves the channel to be closed. */
private fun pinTo(network: Network): PinHandle =
    PinHandle { channel ->
        try {
            network.bindSocket(channel.socket())
            Pinning.Pinned
        } catch (refused: IOException) {
            Pinning.Refused(Thrown(refused))
        }
    }
