@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.PeerRuleTolerated
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** An [Observer] that keeps what it saw, for a test to assert; deliver with the config's lane as usual. */
@OptIn(ExperimentalAtomicApi::class)
public class RecordingObserver : Observer {
    private val kept = AtomicReference<List<Observed>>(emptyList())

    override fun seen(event: Observed) {
        while (true) {
            val now = kept.load()
            if (kept.compareAndSet(now, now + event)) return
        }
    }

    public val events: List<Observed> get() = kept.load()

    /** The rules the app let pass, in order. */
    public val tolerated: List<PeerRuleTolerated> get() = events.filterIsInstance<PeerRuleTolerated>()
}
