@file:OptIn(com.ditchoom.quic.InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.ProbeRefusal
import com.ditchoom.quic.quiche.RouteProbeFailure
import com.ditchoom.quic.quiche.core.conn.AccessGuard
import com.ditchoom.quic.quiche.core.conn.AccessVerdict
import com.ditchoom.quic.quiche.core.conn.ProbeTurn
import com.ditchoom.quic.quiche.core.conn.judgeProbe
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.connectRefusalOf
import com.ditchoom.quic.quiche.refusal

/**
 * A route probe to [peer] that the system refused as it refuses an app the local network is that denial; else the route
 * is unresolved. [turn] says whether it was the first probe to that peer in this process.
 */
internal fun unresolved(
    reason: RouteProbeFailure,
    peer: PathKey,
    access: AccessGuard,
    turn: ProbeTurn,
): Raised =
    when (reason) {
        is RouteProbeFailure.ProbeRefused ->
            when (val refused = reason.refusal()) {
                is ProbeRefusal.Connect ->
                    when (val verdict = access.judgeProbe(connectRefusalOf(refused.error, Thrown(refused.thrown)), peer, turn)) {
                        is AccessVerdict.Denied -> Raised.AccessDenied(verdict.denial)
                        is AccessVerdict.NotDenied -> Raised.RouteUnresolved(reason)
                    }
                is ProbeRefusal.Other -> Raised.RouteUnresolved(reason)
            }
        is RouteProbeFailure.SourceAddressUnknown, is RouteProbeFailure.SourceAddressUnnamed -> Raised.RouteUnresolved(reason)
    }
