@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.transport.TlsConfig
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Who may resume a TLS session: a connection to the same [host] and [port] that makes the same [checks]. Resuming skips the
 * server's certificate, so a session vouches for no more than was checked when it was made.
 */
@ConsistentCopyVisibility
internal data class TlsPeer private constructor(
    val host: Host,
    val port: Port,
    private val checks: TlsConfig,
) {
    companion object {
        /** The protocols [config] offers are no part of it: a resumed connection negotiates its own. */
        fun of(
            host: Host,
            port: Port,
            config: TlsConfig,
        ) = TlsPeer(host, port, config.withApplicationProtocols(emptyList()))
    }
}

/**
 * The client TLS sessions made under one trust, for a platform whose TLS library keeps none. Newest first, at most
 * [PER_PEER] a peer and [IN_ALL] in all; [release] frees one that is dropped. Lock-free.
 */
internal class TlsSessions<S : Any>(
    private val release: (S) -> Unit,
) {
    private class Kept<S : Any>(
        val peer: TlsPeer,
        val session: S,
    )

    private val newestFirst = AtomicReference<List<Kept<S>>>(emptyList())

    /** Keeps [session], now this store's, for the next connection to [peer]. */
    fun keep(
        peer: TlsPeer,
        session: S,
    ) {
        val made = Kept(peer, session)
        while (true) {
            val now = newestFirst.load()
            var others = 0
            val fits = now.filter { it.peer != peer || ++others < PER_PEER }.take(IN_ALL - 1)
            if (newestFirst.compareAndSet(now, listOf(made) + fits)) {
                now.forEach { if (it !in fits) release(it.session) }
                return
            }
        }
    }

    /** Hands [peer]'s newest session, if there is one, to [offer], whose it then is: a TLS 1.3 ticket is offered once (RFC 8446 section C.4). */
    fun take(
        peer: TlsPeer,
        offer: (S) -> Unit,
    ) {
        while (true) {
            val now = newestFirst.load()
            val taken = now.firstOrNull { it.peer == peer } ?: return
            if (newestFirst.compareAndSet(now, now - taken)) return offer(taken.session)
        }
    }

    /** Drops every session. */
    fun clear() = newestFirst.exchange(emptyList()).forEach { release(it.session) }

    internal companion object {
        /** What a server issues with one handshake, usually: two. */
        const val PER_PEER = 2
        const val IN_ALL = 64
    }
}
