package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.transport.Counted
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * What one endpoint tallies: its sockets and its connections. The endpoint makes them with itself and hands them down to its
 * link io and its connections' release. It rides a coroutine context as a [CoroutineContext.Element], so a caller that wants
 * to read an endpoint's tallies makes them first and runs the connect or serve under them (`withContext(ledgers) { ... }`);
 * a connect or serve that finds none makes its own.
 */
@OptIn(InternalSocketApi::class)
internal class Ledgers(
    val links: LinkLedger = LinkLedger(),
    val conns: ConnLedger = ConnLedger(),
) : AbstractCoroutineContextElement(Key),
    Counted {
    override val openLinks: StateFlow<Int> get() = links.sockets
    override val liveConns: StateFlow<Int> get() = conns.unreleased

    /** Suspends until every socket this endpoint opened is closed and every connection it made is released. */
    suspend fun drained() {
        links.sockets.first { it == 0 }
        conns.unreleased.first { it == 0 }
    }

    companion object Key : CoroutineContext.Key<Ledgers>
}

/** The ledgers of the endpoint this coroutine runs under, or new ones: the endpoint is the caller's when the caller made them. */
internal suspend fun endpointLedgers(): Ledgers = coroutineContext[Ledgers] ?: Ledgers()
