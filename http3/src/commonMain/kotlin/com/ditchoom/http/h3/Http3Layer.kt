@file:OptIn(ExperimentalAtomicApi::class, InternalQuicApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicLayerAbove
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Where
import com.ditchoom.transport.Unfinished
import com.ditchoom.transport.UnfinishedWhy
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * HTTP/3 over one QUIC connection, as the connection's close sees it: before a graceful close, [goodbye] (the role's own:
 * a server's two GOAWAYs) and then every request in flight; after it, what [flights] still holds, as [Http3Unfinished]. The
 * answer is the first one given: a second close of the connection answers the same account.
 */
internal class Http3Layer(
    val flights: RequestsInFlight,
    private val goodbye: suspend () -> Unit,
) : QuicLayerAbove {
    private val account = AtomicReference<Account>(Account.Unasked)

    private sealed interface Account {
        data object Unasked : Account

        class Told(
            val unfinished: List<Unfinished>,
        ) : Account
    }

    /** Says the goodbye, once, and returns once no request is in flight. Gives way to cancellation. */
    override suspend fun finish() {
        goodbye()
        flights.awaitNone()
    }

    /** Says the goodbye alone, as a server does at `stopAccepting`: the requests in flight go on. */
    suspend fun sayGoodbye() = goodbye()

    override fun owed(
        at: Where.Link,
        why: UnfinishedWhy,
    ): List<Unfinished> {
        val seen = account.load()
        if (seen is Account.Told) return seen.unfinished
        val requests = flights.owed()
        val made = Account.Told(if (requests.isEmpty()) emptyList() else listOf(Http3Unfinished(at, why, requests)))
        if (account.compareAndSet(seen, made)) return made.unfinished
        return (account.load() as Account.Told).unfinished
    }
}
