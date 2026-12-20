package com.ditchoom.testkit.app

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ReadBack

/**
 * The recorded other side of one protocol, for [appReplayTest]: it answers the connections of the recording that speak its
 * protocol, on the test's network, as the recorded peer did. A peer is a value built from its protocol's own `Default` with one
 * `with…` per option; the test kit of a protocol ships its peer (`HttpPeer` in `:http-testkit`).
 */
@ExperimentalSansIoApi
interface AppPeer {
    /** Whether this peer plays connections that speak [protocol] ([com.ditchoom.sansio.Protocol.name]). */
    fun plays(protocol: String): Boolean

    /**
     * Starts this peer's side of [file] on [run]'s network: the hosts its connections went to answer from now on. Every call it
     * will answer is put in [AppReplay.ledger] before this returns, and a call the app makes that the recording does not hold is
     * [CallLedger.unknown]; the peer never throws for it.
     */
    fun start(
        file: ReadBack.Replayable,
        run: AppReplay,
    )
}
