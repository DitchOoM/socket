package com.ditchoom.http.client

import com.ditchoom.http.ClientConnector
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Origin
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.decrementAndFetch

/**
 * What a client keeps for one origin, held by everyone who uses it: a call that takes a connection, a dial, a connection while it lives. When
 * the last lets go it is [over], in the same step, and nobody holds it again: so an origin is never forgotten under somebody, and two of the
 * same origin never both have connections.
 */
internal abstract class Held {
    private val holders = AtomicInt(0)

    /** Holds it; false once it is over, and the caller looks the origin up again. */
    fun hold(): Boolean {
        while (true) {
            val n = holders.load()
            if (n == OVER) return false
            if (holders.compareAndSet(n, n + 1)) return true
        }
    }

    /** One more holder, taken while there is one. */
    fun holdMore() {
        if (!hold()) throw HeldByNobody()
    }

    fun release() {
        while (true) {
            val n = holders.load()
            if (!holders.compareAndSet(n, if (n == 1) OVER else n - 1)) continue
            if (n == 1) over()
            return
        }
    }

    /** Lets go without ending it: whoever does will [hold] it again, or say [unused]. */
    fun letGo() = holders.decrementAndFetch().let { }

    /** The call that looked it up is done with it: over when nobody holds it. */
    fun unused() {
        if (holders.compareAndSet(0, OVER)) over()
    }

    val isOver: Boolean get() = holders.load() == OVER

    /** Nobody holds it any more. */
    protected abstract fun over()

    private companion object {
        const val OVER = -1
    }
}

/** Something was opened for an origin nobody held: a bug here. */
internal class HeldByNobody : IllegalStateException() {
    override fun toString(): String = "HeldByNobody"
}

/** One [Held] for each origin in use, made by [make]. */
internal class ByOrigin<H : Held>(
    private val make: (Origin) -> H,
) {
    private val all = AtomicReference<Map<Origin, H>>(emptyMap())

    /** The one of [origin], made when there is none that is not over. To use it is to [Held.hold] it, which may say it is over by then. */
    fun at(origin: Origin): H {
        while (true) {
            val before = all.load()
            val found = before[origin]
            if (found != null && !found.isOver) return found
            val made = make(origin)
            if (all.compareAndSet(before, before + (origin to made))) return made
        }
    }

    fun forget(
        origin: Origin,
        held: H,
    ) {
        while (true) {
            val before = all.load()
            if (before[origin] !== held || all.compareAndSet(before, before - origin)) return
        }
    }

    fun list(): Collection<H> = all.load().values
}

/** The origins of a client: found by origin, made on first use, forgotten once their last connection ended. */
internal class Sites(
    private val makings: Makings,
) {
    private val origins = ByOrigin { Site(it, makings, this) }

    /** What was learned of HTTP/3 to each origin: it outlives the origin's site. */
    val http3 = Http3Memory()

    fun at(origin: Origin): Site = origins.at(origin)

    fun forget(site: Site) {
        // A client that is ending still has to say what its end cut here.
        if (!makings.state.isClosed) origins.forget(site.origin, site)
    }

    fun all(): Collection<Site> = origins.list()

    /** How many origins the client remembers (tests). */
    fun count(): Int = origins.list().size
}

/** A connector of one [version] that is made for the owner of the client that uses it: what a module's `withHttp3` installs. */
@InternalHttpApi
public class ConnectorOf(
    public val version: HttpVersion,
    /**
     * Made for the owner of the client, the config its connections dial with ([HttpSettings.connect] applied) and what the client's settings
     * say of each origin's TLS, which holds for this version too.
     */
    public val make: (ConnectionScope, TransportConfig, (Origin.Https) -> TlsConfig) -> ClientConnector,
) {
    public constructor(version: HttpVersion, make: (ConnectionScope) -> ClientConnector) : this(version, { owner, _, _ -> make(owner) })
}

/** The connectors a client was given, by the version each makes. */
internal class Connectors(
    private val all: List<ConnectorOf>,
) {
    sealed interface Found {
        object None : Found

        class One(
            val connector: ClientConnector,
        ) : Found
    }

    fun with(connector: ConnectorOf): Connectors = Connectors(all.filter { it.version != connector.version } + connector)

    /** The connector of [version] made for [owner], the client's own. */
    fun of(
        version: HttpVersion,
        owner: ConnectionScope,
        config: TransportConfig,
        tls: (Origin.Https) -> TlsConfig,
    ): Found {
        for (c in all) if (c.version == version) return Found.One(c.make(owner, config, tls))
        return Found.None
    }

    companion object {
        val None = Connectors(emptyList())
    }
}
