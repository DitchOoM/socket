@file:OptIn(InternalStandbyApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.CellularStandby
import com.ditchoom.network.CellularStandbyHold
import com.ditchoom.network.CellularStandbyState
import com.ditchoom.network.InternalStandbyApi
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.StandbyWait
import com.ditchoom.network.canRouteOffLink
import com.ditchoom.network.networkId
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.handleOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Android holds a radio's network through the process's one shared request for it ([CellularStandby.processDefault], a
 * `ConnectivityManager.requestNetwork` for the radio + `INTERNET`) and pins a `qnet` socket, Android's stack, to its `Network.getNetworkHandle` with
 * `android_setsocknetwork` (API 23; this module's floor is 28). A request the platform refused is answered typed.
 */
internal actual val standbySourceOfThisRuntime: StandbySource = AndroidStandby

private object AndroidStandby : StandbySource.Holdable {
    override fun standing(): Standing = standingOf(CellularStandby.processDefault().state.value)

    override val pace = ClaimPace()

    override fun useAhead(radio: NetworkKind.Radio): RadioTerms = RadioTerms.Said(CellularStandby.processDefault(radio).useAhead())

    override fun <R : NetworkKind.Radio> claim(
        beside: DefaultRoute.Bare,
        radio: R,
    ): StandbyHold<R> = SharedHold(CellularStandby.processDefault(radio).hold(StandbyWait.AtMost(CLAIM_LIMIT_NANOS.nanoseconds)))

    override fun keep(beside: DefaultRoute.Bare): StandbyHold<NetworkKind.Cellular> = SharedHold(CellularStandby.processDefault().hold())
}

/** Refused while the process's cellular request stands refused: a missing permission, or no application `Context`. */
internal fun standingOf(state: CellularStandbyState): Standing =
    when (state) {
        is CellularStandbyState.Refused -> Standing.Refused(QuicRefusal.Platform.StandbyLinkNotHeld)
        CellularStandbyState.Released, is CellularStandbyState.Requesting, is CellularStandbyState.Attached -> Standing.Grantable
    }

/** One connection's hold on the process's shared request for radio [R]. */
private class SharedHold<R : NetworkKind.Radio>(
    private val hold: CellularStandbyHold,
) : StandbyHold<R> {
    override val changes: Flow<StandbyNow> = hold.state.map(::nowOf)

    override fun now(): StandbyNow = nowOf(hold.state.value)

    /** A network the platform attached that traffic crosses and that can be named; nothing else is moved onto. */
    private fun nowOf(state: CellularStandbyState): StandbyNow =
        when (state) {
            is CellularStandbyState.Attached ->
                if (state.link.canRouteOffLink && state.link.networkId != NetworkId.Unidentified) {
                    StandbyNow.Attached(SocketPin.Network(state.link.networkId, handleOf(state.network)), RadioTerms.Said(state.use))
                } else {
                    StandbyNow.Unattached
                }
            CellularStandbyState.Released, is CellularStandbyState.Requesting, is CellularStandbyState.Refused -> StandbyNow.Unattached
        }

    override fun release() = hold.close()
}
