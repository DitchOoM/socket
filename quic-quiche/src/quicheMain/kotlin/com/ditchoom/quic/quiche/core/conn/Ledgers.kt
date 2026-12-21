package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Tallied
import kotlinx.coroutines.flow.StateFlow
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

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
    Tallied {
    override val openLinks: StateFlow<Int> get() = links.sockets
    override val liveConns: StateFlow<Int> get() = conns.unreleased

    companion object Key : CoroutineContext.Key<Ledgers>
}
