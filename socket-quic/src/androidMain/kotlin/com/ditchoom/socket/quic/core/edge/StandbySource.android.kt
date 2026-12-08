package com.ditchoom.socket.quic.core.edge

import android.net.Network
import com.ditchoom.socket.CellularStandby
import com.ditchoom.socket.CellularStandbyHold
import com.ditchoom.socket.CellularStandbyState
import com.ditchoom.socket.canRouteOffLink
import com.ditchoom.socket.networkId
import com.ditchoom.socket.quic.QuicRefusal
import com.ditchoom.socket.quic.core.udp.PinHandle
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.handleOf
import com.ditchoom.socket.transport.NetworkId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Android holds cellular data attached through the process's one [CellularStandby] (a `ConnectivityManager.requestNetwork`
 * for cellular + `INTERNET`) and pins a `qnet` socket, Android's stack, to its `Network.getNetworkHandle` with
 * `android_setsocknetwork` (API 23; this module's floor is 28). A request the platform refused is answered typed.
 */
internal actual val standbySourceOfThisRuntime: StandbySource =
    StandbySource.Holdable(standing = { standingOf(CellularStandby.processDefault().state.value) }) {
        // Android's stack is the native one, `qnet`, on every device.
        CellularHold(CellularStandby.processDefault().hold(), ::handleOf)
    }

/** Refused while the process's cellular request stands refused: a missing permission, or no application `Context`. */
internal fun standingOf(state: CellularStandbyState): Standing =
    when (state) {
        is CellularStandbyState.Refused -> Standing.Refused(QuicRefusal.Platform.StandbyLinkNotHeld)
        CellularStandbyState.Released, is CellularStandbyState.Requesting, is CellularStandbyState.Attached -> Standing.Grantable
    }

/** One connection's [CellularStandbyHold]; [pinOf] is the attached network in the form this runtime's stack pins. */
private class CellularHold(
    private val hold: CellularStandbyHold,
    private val pinOf: (Network) -> PinHandle,
) : StandbyHold {
    override val changes: Flow<StandbyNow> = hold.state.map(::nowOf)

    override fun now(): StandbyNow = nowOf(hold.state.value)

    /** A network the platform attached that traffic crosses and that can be named; nothing else is moved onto. */
    private fun nowOf(state: CellularStandbyState): StandbyNow =
        when (state) {
            is CellularStandbyState.Attached ->
                if (state.link.canRouteOffLink && state.link.networkId != NetworkId.Unidentified) {
                    StandbyNow.Attached(SocketPin.Network(state.link.networkId, pinOf(state.network)))
                } else {
                    StandbyNow.Unattached
                }
            CellularStandbyState.Released, is CellularStandbyState.Requesting, is CellularStandbyState.Refused -> StandbyNow.Unattached
        }

    override fun release() = hold.close()
}
