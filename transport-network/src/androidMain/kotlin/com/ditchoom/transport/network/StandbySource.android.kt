@file:OptIn(InternalStandbyApi::class)

package com.ditchoom.transport.network

import com.ditchoom.network.CellularStandby
import com.ditchoom.network.CellularStandbyHold
import com.ditchoom.network.CellularStandbyState
import com.ditchoom.network.InternalStandbyApi
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.StandbyWait
import com.ditchoom.network.canRouteOffLink
import com.ditchoom.network.networkId
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.NetworkPin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Android holds a radio's network through the process's one shared request for it ([CellularStandby.processDefault], a
 * `ConnectivityManager.requestNetwork` for the radio + `INTERNET`), and a socket is put on it by its `Network.getNetworkHandle`
 * (`android_setsocknetwork`, `Network.bindSocket`).
 */
@EngineApi
actual val standbySourceOfThisDevice: StandbySource = AndroidStandby

private object AndroidStandby : StandbySource.Holdable {
    override fun standing(): StandbyGrant = grantOf(CellularStandby.processDefault().state.value)

    override val pace = StandbyPace()

    override fun useAhead(radio: NetworkKind.Radio): RadioTerms = RadioTerms.Said(CellularStandby.processDefault(radio).useAhead())

    override fun <R : NetworkKind.Radio> claim(
        beside: BesideDefault.May,
        radio: R,
    ): StandbyHold<R> = SharedHold(CellularStandby.processDefault(radio).hold(StandbyWait.AtMost(CLAIM_LIMIT)))

    override fun keep(beside: BesideDefault.May): StandbyHold<NetworkKind.Cellular> = SharedHold(CellularStandby.processDefault().hold())
}

/** Refused while the process's cellular request stands refused: a missing permission, or no application `Context`. */
internal fun grantOf(state: CellularStandbyState): StandbyGrant =
    when (state) {
        is CellularStandbyState.Refused -> StandbyGrant.NotHeld
        CellularStandbyState.Released, is CellularStandbyState.Requesting, is CellularStandbyState.Attached -> StandbyGrant.Granted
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
                    StandbyNow.Attached(
                        state.link.networkId,
                        NetworkPin.Handle(state.network.networkHandle),
                        RadioTerms.Said(state.use),
                    )
                } else {
                    StandbyNow.Unattached
                }
            CellularStandbyState.Released, is CellularStandbyState.Requesting, is CellularStandbyState.Refused -> StandbyNow.Unattached
        }

    override fun release() = hold.close()
}
