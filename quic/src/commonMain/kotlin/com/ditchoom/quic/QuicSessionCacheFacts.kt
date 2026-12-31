@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic

import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put
import com.ditchoom.transport.InternalSocketApi
import kotlin.time.Duration

/**
 * The app's own ticket cache did not do what a connection asked of it, for [why]. The connection went on without the ticket and is none the
 * worse: a cache that throws or hangs never fails a connect. [call] is which of the cache's calls it was.
 */
@Value
class QuicSessionCacheFailed
    @InternalQuicApi
    constructor(
        val call: SessionCacheCall,
        val why: SessionCacheFault,
        override val at: Where,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) {
            out.put("call", Shown(call.toString()))
            out.put("why", Shown(why.toString()))
        }
    }

/** Which call of a [com.ditchoom.quic.session.QuicSessionCache] failed. */
sealed interface SessionCacheCall {
    data object Take : SessionCacheCall

    data object Keep : SessionCacheCall

    data object Restore : SessionCacheCall
}

/** How a call of the app's cache failed. */
sealed interface SessionCacheFault {
    /** It threw [cause]. */
    @Value
    class Threw(
        val cause: Throwable,
    ) : SessionCacheFault {
        override fun toString(): String = "Threw(${cause::class.simpleName})"
    }

    /** A `take` was not answered in [waited], which is as long as a connect waits for it; a ticket that comes later is handed back. */
    @Value
    class TooSlow(
        val waited: Duration,
    ) : SessionCacheFault
}
