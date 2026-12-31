@file:OptIn(ExperimentalAtomicApi::class, ExperimentalSansIoApi::class, InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.Published
import com.ditchoom.io.within
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.WaitEnd
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.milliseconds

/** What a connect does with the app's own ticket cache, when it has one. */
internal class CacheAsk private constructor(
    /**
     * Done once the cache has been asked, and has a late ticket back. What the connection tells it later waits for this: a take that is slow never
     * takes the ticket its own connection won.
     */
    val over: Job,
    private val waits: Waits,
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
        ): CacheAsk {
            val store = options.sessionStore
            if (store !is QuicSessionStore.Supplied || credentials is ClientIdentityLoan.Presenting) return Nobody
            val key = QuicSessionKey.of(identity, port, options)
            return when (options.resumption) {
                is QuicResumption.None -> AskedCache(store.cache, key, clock).let { CacheAsk(it.over, Waits.For(it)) }
                is QuicResumption.Resume, is QuicResumption.ResumeWithEarlyData ->
                    CacheAsk(store.cache.inBackground { take(key).let { } }, Waits.ForNothing)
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
        cache.inBackground {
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
        return taken()
    }

    fun close() {
        when (val left = taken()) {
            is QuicSessionTicketState.Issued -> cache.inBackground { restore(key, left.ticket) }.let { }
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

/** Runs [work] on this cache on a background dispatcher. No connection fails for its cache: an exception ends [work], and nothing else. */
internal fun QuicSessionCache.inBackground(work: suspend QuicSessionCache.() -> Unit): Job =
    CoroutineScope(Dispatchers.Default).launch {
        // The app's own code, for a ticket that only saves a round trip.
        handlerCode(failed = ::appCodeFailed) { work() }
    }
