@file:OptIn(ExperimentalAtomicApi::class, ExperimentalSansIoApi::class, InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.Published
import com.ditchoom.io.within
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicSessionCacheFailed
import com.ditchoom.quic.SessionCacheCall
import com.ditchoom.quic.SessionCacheFault
import com.ditchoom.quic.WaitEnd
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** What a connect does with the app's own ticket cache, when it has one. */
internal class CacheAsk private constructor(
    /**
     * Done once the cache has been asked, and has a late ticket back. What the connection tells it later waits for this: a take that is slow never
     * takes the ticket its own connection won.
     */
    val over: Job,
    private val waits: Waits,
    /** Where the cache's failures are told: the connect's observer. */
    val told: CacheTold = CacheTold.Nobody,
) {
    private sealed interface Waits {
        /** No cache is asked, or the one a ticket is taken out of only so that nobody offers it. */
        data object ForNothing : Waits

        class For(
            val ticket: AskedCache,
        ) : Waits
    }

    /** The ticket the connection offers: the cache's, or [QuicSessionTicketState.NotIssued] where it has none, gave none in time or threw. */
    suspend fun ticket(): QuicSessionTicketState =
        when (waits) {
            is Waits.ForNothing -> QuicSessionTicketState.NotIssued
            is Waits.For -> waits.ticket.ticket()
        }

    /** The connect is over: a ticket nobody took from here goes back to the cache. */
    fun close() =
        when (waits) {
            is Waits.ForNothing -> Unit
            is Waits.For -> waits.ticket.close()
        }

    companion object {
        /** Asks nothing. */
        val Nobody: CacheAsk = CacheAsk(Job().apply { complete().let { } }, Waits.ForNothing)

        /**
         * Asks the cache of [options], if it has one, for the ticket kept for its server, as a connect begins. A connection that offers a ticket of
         * its own takes the kept one out all the same and waits for nothing; one that presents an identity leaves the cache alone.
         */
        fun of(
            options: QuicClientOptions,
            identity: Host,
            port: Port,
            credentials: ClientIdentityLoan,
            clock: Clock,
            told: CacheTold = CacheTold.Nobody,
        ): CacheAsk {
            val store = options.sessionStore
            if (store !is QuicSessionStore.Supplied || credentials is ClientIdentityLoan.Presenting) return Nobody
            val key = QuicSessionKey.of(identity, port, options)
            return when (options.resumption) {
                is QuicResumption.None -> AskedCache(store.cache, key, clock, told).let { CacheAsk(it.over, Waits.For(it), told) }
                is QuicResumption.Resume, is QuicResumption.ResumeWithEarlyData ->
                    CacheAsk(store.cache.inBackground(told, SessionCacheCall.Take) { take(key).let { } }, Waits.ForNothing, told)
            }
        }
    }
}

/**
 * The app's [cache], asked for the ticket of [key] on a background dispatcher, beside the connect's own setup. The connect waits for the answer until
 * [LONGEST_WAIT] after it asked, and dials on without it then; an answer that comes later is handed back.
 */
@Published
private class AskedCache(
    private val cache: QuicSessionCache,
    private val key: QuicSessionKey,
    private val clock: Clock,
    private val told: CacheTold,
) {
    private sealed interface Answer {
        data object Awaited : Answer

        class Here(
            val ticket: QuicSessionTicketState,
        ) : Answer

        /** The connection has it, or nobody wants it any more. */
        data object Over : Answer
    }

    private val answer = AtomicReference<Answer>(Answer.Awaited)
    private val answered = CompletableDeferred<Unit>()
    private val until = WaitEnd.of(LONGEST_WAIT, clock)

    val over: Job =
        cache.inBackground(told, SessionCacheCall.Take) {
            var got: QuicSessionTicketState = QuicSessionTicketState.NotIssued
            try {
                got = take(key)
            } finally {
                val here = answer.compareAndSet(Answer.Awaited, Answer.Here(got))
                answered.complete(Unit)
                if (!here && got is QuicSessionTicketState.Issued) restore(key, got.ticket)
            }
        }

    suspend fun ticket(): QuicSessionTicketState {
        // What is there is taken outside the wait, so a wait whose time is up as the answer comes drops nothing.
        clock.within(until.left(clock), { }) { answered.await() }
        if (!answered.isCompleted) told.slow(LONGEST_WAIT)
        return taken()
    }

    fun close() {
        when (val left = taken()) {
            is QuicSessionTicketState.Issued -> cache.inBackground(told, SessionCacheCall.Restore) { restore(key, left.ticket) }.let { }
            is QuicSessionTicketState.NotIssued -> Unit
        }
    }

    private fun taken(): QuicSessionTicketState =
        when (val was = answer.exchange(Answer.Over)) {
            is Answer.Here -> was.ticket
            is Answer.Awaited, is Answer.Over -> QuicSessionTicketState.NotIssued
        }

    private companion object {
        /** How long after it was asked a cache may still hold its connect up. */
        val LONGEST_WAIT = 50.milliseconds
    }
}

/**
 * Runs [work], one [call] of this cache, on a background dispatcher. No connection fails for its cache: what [work] throws ends it and nothing
 * else, and [told] is told.
 */
internal fun QuicSessionCache.inBackground(
    told: CacheTold,
    call: SessionCacheCall,
    work: suspend QuicSessionCache.() -> Unit,
): Job =
    CoroutineScope(Dispatchers.Default).launch {
        // The app's own code, for a ticket that only saves a round trip.
        handlerCode(
            failed = { thrown ->
                told.threw(call, thrown)
                appCodeFailed(thrown)
            },
        ) { work() }
    }

/** Where the failures of the app's ticket cache are told: the connect's observer, as [at] the connection. */
internal class CacheTold(
    private val watch: Watch,
    private val at: Where,
) {
    fun threw(
        call: SessionCacheCall,
        cause: Throwable,
    ) = tell(call, SessionCacheFault.Threw(cause))

    /** A `take` was not answered in [waited]. */
    fun slow(waited: Duration) = tell(SessionCacheCall.Take, SessionCacheFault.TooSlow(waited))

    private fun tell(
        call: SessionCacheCall,
        why: SessionCacheFault,
    ) {
        if (watch is Watch.On) watch.offer(QuicSessionCacheFailed(call, why, at))
    }

    companion object {
        val Nobody = CacheTold(Watch.Off, Where.Network)
    }
}
