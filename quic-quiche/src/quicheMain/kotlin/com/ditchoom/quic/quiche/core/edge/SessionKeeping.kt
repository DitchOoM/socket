@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.SessionCacheCall
import com.ditchoom.quic.quiche.KeptToken
import com.ditchoom.quic.quiche.core.conn.ClientTokens
import com.ditchoom.quic.quiche.core.conn.KeptTicket
import com.ditchoom.quic.quiche.core.conn.Offer
import com.ditchoom.quic.quiche.core.conn.TokenHome
import com.ditchoom.quic.quiche.core.conn.TokenOffer
import com.ditchoom.quic.quiche.core.conn.setToken
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionMemory
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.session.SessionTrust
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable

/** What becomes of the session tickets a connection receives. */
internal sealed interface TicketHome {
    /** A server's: it receives none. */
    data object NoneCome : TicketHome
}

/** Where a client connection's session ticket goes once its server issues it, with the check it is won under ([wonUnder]). */
internal sealed interface ClientTicketHome : TicketHome {
    /** Nowhere: the caller reads it from the connection. */
    class NotKept(
        val trust: SessionTrust,
    ) : ClientTicketHome

    /** A client presenting an identity neither offers a ticket nor makes one available for a later connection. */
    class Disabled(
        val trust: SessionTrust,
    ) : ClientTicketHome

    /** The library's memory, kept on the connection's own thread: lock-free, and no caller code. */
    class Memory(
        val memory: QuicSessionMemory,
        val key: QuicSessionKey,
    ) : ClientTicketHome

    /** The app's cache, told on a background dispatcher, once it has been [asked] for this connection's own: never caller code on the connection's thread. */
    class Supplied(
        val cache: QuicSessionCache,
        val key: QuicSessionKey,
        val asked: Job,
        val told: CacheTold,
    ) : ClientTicketHome {
        fun tell(
            call: SessionCacheCall,
            what: suspend QuicSessionCache.() -> Unit,
        ) {
            val _ =
                cache.inBackground(told, call) {
                    asked.join()
                    what()
                }
        }
    }
}

/** The check the connection's tickets are won under: the one its key of the kept sessions goes by. */
internal fun ClientTicketHome.wonUnder(): SessionTrust =
    when (this) {
        is ClientTicketHome.NotKept -> trust
        is ClientTicketHome.Disabled -> trust
        is ClientTicketHome.Memory -> key.trust
        is ClientTicketHome.Supplied -> key.trust
    }

/** Whether a client connection offers a ticket it took from its store, which goes back there if it is never sent. */
internal sealed interface Taken {
    /** None: the store had none, or the caller offers its own, which the kept one must not repeat. */
    data object NoneTaken : Taken

    class Offering(
        val ticket: QuicSessionTicket,
    ) : Taken
}

/** What a client connection offers, the ticket it took for that, where its own ticket goes, and its token's home. */
internal class SessionPlan(
    val resumption: QuicResumption,
    val taken: Taken,
    val home: ClientTicketHome,
    val tokens: TokenHome,
)

/** What quiche took of a [SessionPlan], and what it took from its stores (ticket, token), by whether it has been sent. */
internal class Planned(
    val offer: Offer,
    val kept: KeptTicket,
)

/**
 * Offers [plan]'s session and kept token on [q], a client connection not yet sent on. A ticket that was withheld or that quiche refused is dropped;
 * one it took, and a token, are [KeptTicket.Unsent] until the connection writes a datagram. If the offer throws, both go
 * back at once; a token quiche refused goes back too, since no datagram can carry it.
 */
internal fun offerPlanned(
    q: QuicheConnRef,
    plan: SessionPlan,
    factory: BufferFactory,
): Planned {
    val unsent =
        when (val taken = plan.taken) {
            is Taken.NoneTaken -> KeptTicket.None
            is Taken.Offering -> KeptTicket.Unsent(Runnable { plan.home.restore(taken.ticket) })
        }
    val offer = unsent.backIfThrows { offerOf(q, plan.resumption, plan.home.wonUnder(), factory) }
    val kept =
        when (offer) {
            is Offer.Offered -> unsent
            is Offer.Unusable, is Offer.Withheld, is Offer.NoTicket -> KeptTicket.None
        }
    return Planned(offer, plan.tokens.offered(q, factory, kept))
}

/** [ticket] and, if this home keeps a token for the server, that token set on [q]: what goes back if never sent. */
private fun TokenHome.offered(
    q: QuicheConnRef,
    factory: BufferFactory,
    ticket: KeptTicket,
): KeptTicket =
    when (this) {
        is TokenHome.NotKept -> ticket
        is TokenHome.Memory ->
            when (val taken = memory.take(key)) {
                is KeptToken.None -> ticket
                is KeptToken.Held -> {
                    val back = Runnable { memory.restore(key, taken.token) }
                    val both = ticket.and(back)
                    when (both.backIfThrows { q.setToken(taken.token, factory) }) {
                        is TokenOffer.Offered -> both
                        is TokenOffer.Refused -> ticket.also { back.run() }
                    }
                }
            }
    }

/** This and [back]: one [KeptTicket.Unsent] whose hand-back runs both. Only before the connection starts. */
private fun KeptTicket.and(back: Runnable): KeptTicket =
    when (this) {
        is KeptTicket.Unsent ->
            KeptTicket.Unsent(
                Runnable {
                    this.back.run()
                    back.run()
                },
            )
        is KeptTicket.None, is KeptTicket.Sent, is KeptTicket.Returned -> KeptTicket.Unsent(back)
    }

/** How far a step of the connect before its connection starts got. */
private enum class StartStep { Running, Returned }

/** Runs [block], a step of the connect before its connection starts; if it does not return, the unsent ticket goes back. */
internal fun <T> KeptTicket.backIfThrows(block: () -> T): T {
    var step = StartStep.Running
    try {
        return block().also { step = StartStep.Returned }
    } finally {
        when (step) {
            StartStep.Returned -> Unit
            StartStep.Running ->
                when (this) {
                    is KeptTicket.Unsent -> back.run()
                    is KeptTicket.None, is KeptTicket.Sent, is KeptTicket.Returned -> Unit
                }
        }
    }
}

/**
 * The session a client connection to [identity]:[port] offers. The kept ticket for its server is taken out whatever
 * the connection offers, so no ticket goes out twice: it is offered as [QuicResumption.Resume] when the caller offers
 * none of its own, and discarded when the caller does. Never 0-RTT: only a caller's own block writes early data.
 * A client presenting an identity leaves the session store untouched and always performs a full handshake.
 */
internal fun sessionPlan(
    options: QuicClientOptions,
    identity: Host,
    port: Port,
    tokens: ClientTokens = ClientTokens.NotKept,
    credentials: ClientIdentityLoan = ClientIdentityLoan.Anonymous,
    /** What the app's own cache answered ([CacheAsk]), when the options name one. */
    supplied: QuicSessionTicketState = QuicSessionTicketState.NotIssued,
    asked: Job = CacheAsk.Nobody.over,
    told: CacheTold = CacheTold.Nobody,
): SessionPlan {
    val key = QuicSessionKey.of(identity, port, options)
    val tokenHome = TokenHome.of(tokens, key)
    if (credentials is ClientIdentityLoan.Presenting) {
        return SessionPlan(QuicResumption.None, Taken.NoneTaken, ClientTicketHome.Disabled(key.trust), tokenHome)
    }
    return when (val store = options.sessionStore) {
        is QuicSessionStore.NotKept -> SessionPlan(options.resumption, Taken.NoneTaken, ClientTicketHome.NotKept(key.trust), tokenHome)
        is QuicSessionStore.InMemory ->
            planned(options.resumption, store.memory.takeNow(key), ClientTicketHome.Memory(store.memory, key), tokenHome)
        is QuicSessionStore.Supplied ->
            planned(options.resumption, supplied, ClientTicketHome.Supplied(store.cache, key, asked, told), tokenHome)
    }
}

private fun planned(
    own: QuicResumption,
    kept: QuicSessionTicketState,
    home: ClientTicketHome,
    tokens: TokenHome,
): SessionPlan =
    when (own) {
        is QuicResumption.None ->
            when (kept) {
                is QuicSessionTicketState.NotIssued -> SessionPlan(QuicResumption.None, Taken.NoneTaken, home, tokens)
                is QuicSessionTicketState.Issued ->
                    SessionPlan(
                        QuicResumption.Resume(kept.ticket),
                        Taken.Offering(kept.ticket),
                        home,
                        tokens,
                    )
            }
        is QuicResumption.Resume, is QuicResumption.ResumeWithEarlyData -> SessionPlan(own, Taken.NoneTaken, home, tokens)
    }

/** Keeps [ticket] for the next connection to its server; called on the connection's thread. */
internal fun ClientTicketHome.keep(ticket: QuicSessionTicket) {
    when (this) {
        is ClientTicketHome.NotKept, is ClientTicketHome.Disabled -> Unit
        is ClientTicketHome.Memory -> memory.keepNow(key, ticket)
        is ClientTicketHome.Supplied -> tell(SessionCacheCall.Keep) { keep(key, ticket) }
    }
}

/** Hands back [ticket], taken for a connection that never sent it; on the connect's or the connection's thread. */
private fun ClientTicketHome.restore(ticket: QuicSessionTicket) {
    when (this) {
        is ClientTicketHome.NotKept, is ClientTicketHome.Disabled -> Unit
        is ClientTicketHome.Memory -> memory.restoreNow(key, ticket)
        is ClientTicketHome.Supplied -> tell(SessionCacheCall.Restore) { restore(key, ticket) }
    }
}
