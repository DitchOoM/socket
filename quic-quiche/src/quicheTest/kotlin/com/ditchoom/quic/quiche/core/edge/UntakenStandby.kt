package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkUse
import com.ditchoom.transport.network.DefaultRoute
import com.ditchoom.transport.network.RadioTerms
import com.ditchoom.transport.network.StandbyGrant
import com.ditchoom.transport.network.StandbyHold
import com.ditchoom.transport.network.StandbyPace
import com.ditchoom.transport.network.StandbySource

/** A source that answers [standing] and whose links nothing may take. */
internal class UntakenStandby(
    private val standing: StandbyGrant = StandbyGrant.Granted,
) : StandbySource.Holdable {
    override fun standing(): StandbyGrant = standing

    override val pace = StandbyPace()

    override fun useAhead(radio: NetworkKind.Radio): RadioTerms = RadioTerms.Said(NetworkUse.Home)

    /** The same source on a platform that keeps no radio ready. */
    val claimable: StandbySource.Claimable = object : StandbySource.Claimable by this {}

    override fun <R : NetworkKind.Radio> claim(
        beside: DefaultRoute.Bare,
        radio: R,
    ): StandbyHold<R> = throw AssertionError("a claim on $radio was made")

    override fun keep(beside: DefaultRoute.Bare): StandbyHold<NetworkKind.Cellular> = throw AssertionError("cellular was kept")
}
