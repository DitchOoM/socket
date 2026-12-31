@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.quic.session

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Value
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.offering
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration.Companion.days
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Where a client keeps the session tickets its servers issue, so that reconnecting to a server it has talked to before
 * resumes the session (RFC 8446 §2.2): one round trip, no certificate chain on the wire, with nothing for the app to do.
 *
 * A kept ticket is offered as [QuicResumption.Resume] — never with 0-RTT, which only a
 * [QuicResumption.ResumeWithEarlyData] the app writes sends. Each ticket is sent at most once, because a ticket sent
 * twice lets an observer link the two connections (RFC 8446 §C.4); the ticket the resumed connection receives replaces
 * it. A connect that fails before any of its datagrams left hands its ticket back, so the next one still resumes. A
 * connection that offers a ticket of the app's own discards the one kept for its server.
 *
 * ```kotlin
 * import kotlin.time.TimeSource
 *
 * // The default: tickets live in this process's memory.
 * QuicClientOptions.Default
 * // Never resume on its own.
 * QuicClientOptions.Default.withSessionStore(QuicSessionStore.NotKept)
 * // A store per signed-in account, so the accounts' connections cannot be linked through a ticket.
 * QuicClientOptions.Default.withSessionStore(QuicSessionStore.InMemory(QuicSessionMemory(TimeSource.Monotonic)))
 * ```
 */
sealed interface QuicSessionStore {
    /** No ticket is kept: a connection resumes only from a ticket the app offers in [QuicClientOptions.resumption]. */
    data object NotKept : QuicSessionStore

    /** Tickets are kept in [memory], the library's own store, on the connection's own thread. */
    @Value
    class InMemory(
        val memory: QuicSessionMemory,
    ) : QuicSessionStore

    /**
     * Tickets are kept in the app's [cache], which only ever runs on a background dispatcher. A connect asks it for a ticket and dials on: a cache
     * that throws, or that has not answered after a short wait, only costs that connection its resumption, never the connection.
     */
    @Value
    class Supplied(
        val cache: QuicSessionCache,
    ) : QuicSessionStore

    companion object {
        /** This process's memory, shared by every connection that does not choose another store. */
        val Default: QuicSessionStore = InMemory(QuicSessionMemory.Process)
    }
}

/**
 * An app's own ticket store, for [QuicSessionStore.Supplied]. A ticket holds the session's resumption secret: keep it
 * like a credential.
 *
 * Every call may suspend, and may read a file or ask a key store. Nothing waits for [keep] and [restore], and [take] holds a connect up for a short
 * time at most: a ticket that comes later is handed back through [restore]. What a call throws is dropped: no connection fails for its cache.
 *
 * An app implements this interface (it is the point of [QuicSessionStore.Supplied]), so it is open to implementers with no opt-in: a
 * member added later has a default body.
 */
interface QuicSessionCache {
    /**
     * Removes the ticket kept for [server] and returns it, or [QuicSessionTicketState.NotIssued]. Must be atomic: a
     * ticket handed to two connections is offered twice. Return none older than [QuicSessionMemory.MAX_AGE].
     */
    suspend fun take(server: QuicSessionKey): QuicSessionTicketState

    /** Keeps [ticket] for [server] in place of any older one. */
    suspend fun keep(
        server: QuicSessionKey,
        ticket: QuicSessionTicket,
    )

    /**
     * Hands back [ticket], which [take] returned for [server] and no connection sent: its connect failed before any
     * datagram left. Keep it as it was, age included, unless a ticket was kept for [server] since.
     */
    suspend fun restore(
        server: QuicSessionKey,
        ticket: QuicSessionTicket,
    )
}

/**
 * Which server a ticket resumes: the name TLS sent, the port, the application protocols offered, and everything that
 * decides whether the server's certificate is trusted. Resuming skips the certificate, so a ticket is offered only under the
 * check it was won under; the ticket carries that check too, whatever a cache answers for a key. A key with verifiers of the
 * app's own is equal only within one process, and only to one with the same verifiers.
 */
class QuicSessionKey private constructor(
    val serverName: String,
    val port: Int,
    val applicationProtocols: List<ApplicationProtocol>,
    /** The name and how the certificate is checked: what a ticket kept under this key carries too. */
    @InternalQuicApi val trust: SessionTrust,
) {
    override fun equals(other: Any?): Boolean =
        other is QuicSessionKey &&
            serverName == other.serverName &&
            port == other.port &&
            applicationProtocols == other.applicationProtocols &&
            trust == other.trust

    override fun hashCode(): Int = ((serverName.hashCode() * 31 + port) * 31 + applicationProtocols.hashCode()) * 31 + trust.hashCode()

    override fun toString(): String = "QuicSessionKey($serverName:$port, $applicationProtocols)"

    companion object {
        /**
         * The key of a client connection to the server whose identity is [identity], on [port], that offers [alpn] and is made with [options]: the one
         * the library keeps and takes that connection's tickets under, so an app can put a ticket of its own into its cache.
         */
        fun of(
            identity: Host,
            port: Port,
            alpn: Alpn,
            options: QuicClientOptions,
        ): QuicSessionKey = of(identity, port, options.offering(alpn))

        /** [of], with [options] that hold what is offered already, as an engine is given them. */
        @InternalQuicApi
        fun of(
            identity: Host,
            port: Port,
            options: QuicClientOptions,
        ): QuicSessionKey =
            QuicSessionKey(
                identity.certificateHost,
                port.number,
                options.applicationProtocols,
                SessionTrust.of(identity, options.certificateCheck, options.sessionHashes),
            )
    }
}

/**
 * The library's ticket store: one ticket per server, newest wins, at most [SERVERS] servers (the least recently kept
 * leaves first), none older than [MAX_AGE]. A taken ticket stays lent until a newer one replaces it, so [restore] can
 * hand it back with its age. Lock-free: every change publishes a new immutable snapshot. A ticket the
 * server issued for less than [MAX_AGE] is not offered after its own lifetime either: TLS checks it before offering.
 * [timeSource] measures a ticket's age.
 */
@OptIn(InternalIoApi::class)
class QuicSessionMemory(
    private val timeSource: TimeSource,
) : QuicSessionCache {
    /** A memory whose tickets age on [clocks]: the configuration's, so a simulation that drives them ages the tickets. */
    constructor(clocks: Clocks) : this(clocks.marks)

    /** A server's ticket: [Held] to be taken, or [Lent] to a connection, which may hand it back unsent. */
    private sealed interface Entry {
        val ticket: QuicSessionTicket
        val at: TimeMark

        class Held(
            override val ticket: QuicSessionTicket,
            override val at: TimeMark,
        ) : Entry

        class Lent(
            override val ticket: QuicSessionTicket,
            override val at: TimeMark,
        ) : Entry
    }

    private val held = AtomicReference<Map<QuicSessionKey, Entry>>(emptyMap())

    override suspend fun take(server: QuicSessionKey): QuicSessionTicketState = takeNow(server)

    override suspend fun keep(
        server: QuicSessionKey,
        ticket: QuicSessionTicket,
    ) = keepNow(server, ticket)

    override suspend fun restore(
        server: QuicSessionKey,
        ticket: QuicSessionTicket,
    ) = restoreNow(server, ticket)

    /** [take], for a connection's own thread: it never waits, as neither do [keepNow] and [restoreNow]. */
    @InternalQuicApi
    fun takeNow(server: QuicSessionKey): QuicSessionTicketState {
        while (true) {
            val now = held.load()
            val found =
                when (val entry = now[server]) {
                    is Entry.Held -> entry
                    is Entry.Lent, null -> return QuicSessionTicketState.NotIssued
                }
            val fresh = found.at.elapsedNow() <= MAX_AGE
            val next = if (fresh) now.replacing(server, Entry.Lent(found.ticket, found.at)) else now - server
            if (held.compareAndSet(now, next)) {
                return if (fresh) QuicSessionTicketState.Issued(found.ticket) else QuicSessionTicketState.NotIssued
            }
        }
    }

    /** [keep], at once. */
    @InternalQuicApi
    fun keepNow(
        server: QuicSessionKey,
        ticket: QuicSessionTicket,
    ) {
        val entry = Entry.Held(ticket, timeSource.markNow())
        while (true) {
            val now = held.load()
            val next = LinkedHashMap<QuicSessionKey, Entry>(now)
            next.remove(server)
            next[server] = entry
            if (next.size > SERVERS) next.remove(next.keys.first())
            if (held.compareAndSet(now, next)) return
        }
    }

    /** [restore], at once. */
    @InternalQuicApi
    fun restoreNow(
        server: QuicSessionKey,
        ticket: QuicSessionTicket,
    ) {
        while (true) {
            val now = held.load()
            val lent =
                when (val entry = now[server]) {
                    is Entry.Lent -> if (entry.ticket === ticket) entry else return
                    is Entry.Held, null -> return
                }
            if (held.compareAndSet(now, now.replacing(server, Entry.Held(lent.ticket, lent.at)))) return
        }
    }

    /** A copy with [server]'s entry replaced in place, so the order of keeping is unchanged. */
    private fun Map<QuicSessionKey, Entry>.replacing(
        server: QuicSessionKey,
        entry: Entry,
    ): Map<QuicSessionKey, Entry> = LinkedHashMap(this).also { it[server] = entry }

    companion object {
        /** The longest a ticket may be used (RFC 8446 §4.6.1). */
        val MAX_AGE = 7.days

        /** The most servers one memory keeps a ticket for. */
        const val SERVERS = 64

        /** This process's memory: [QuicSessionStore.Default]. */
        val Process = QuicSessionMemory(clocks = Clocks.System)
    }
}
