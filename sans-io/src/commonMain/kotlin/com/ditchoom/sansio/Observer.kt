package com.ditchoom.sansio

import kotlin.jvm.JvmInline

/**
 * Sees what connections, servers and sessions did: one [Observed] fact at a time, in the order they happened. It comes
 * with a config (`TransportConfig.withObserver`), never attached to a live connection. It runs on its own delivery job:
 * never on a connection's loop, never on the caller, never on a main thread, and never concurrently with itself. It
 * cannot change or veto anything. What it throws is not caught: it reaches that thread's uncaught handler with its own
 * stack trace (on Android, a crash).
 *
 * ```
 * val log = Observer { e -> logger.log("$e") }
 * val config = TransportConfig.Default.withObserver(log + metrics)
 * ```
 */
@ExperimentalSansIoApi
public fun interface Observer {
    public fun seen(event: Observed)

    /** This, then [other], for every event; [None] on either side is the other one. */
    public operator fun plus(other: Observer): Observer =
        when {
            other === None -> this
            this === None -> other
            else -> Both(this, other)
        }

    public companion object {
        /** Sees nothing; a config holding it pays nothing. The default. */
        public val None: Observer =
            object : Observer {
                override fun seen(event: Observed) = Unit

                override fun toString(): String = "Observer.None"
            }
    }
}

@ExperimentalSansIoApi
private class Both(
    private val first: Observer,
    private val second: Observer,
) : Observer {
    override fun seen(event: Observed) {
        first.seen(event)
        second.seen(event)
    }

    override fun toString(): String = "$first + $second"
}

/**
 * One fact an [Observer] sees; every implementation is a [Fact] (the build checks it), whose text goes through a
 * [FactWriter]. Open: each layer adds one sealed parent of its own (`SocketObserved`, `QuicObserved`,
 * `NetworkObserved`, [SessionObserved]), so an app's `when` matches the layer it cares about.
 */
@ExperimentalSansIoApi
public interface Observed : Traced {
    /** How much it matters: derived from the fact, never stored beside it. */
    public val level: Level
}

/** How much an [Observed] fact matters. */
@ExperimentalSansIoApi
@JvmInline
public value class Level private constructor(
    private val rank: Int,
) {
    override fun toString(): String =
        when (rank) {
            0 -> "Info"
            1 -> "Warning"
            else -> "Problem"
        }

    public companion object {
        /** It happened as it should: a connect, a clean end. */
        public val Info: Level = Level(0)

        /** Something degraded and the library coped: a lost link, a held step, dropped events. */
        public val Warning: Level = Level(1)

        /** Something is wrong: a handler or our own machinery threw, a peer broke its protocol. */
        public val Problem: Level = Level(2)
    }
}

/** What an [Observed] fact happened to. */
@ExperimentalSansIoApi
public sealed interface Where {
    /** One connection, by the [name] its events share (`tcp#12`, `quic#7`). */
    public class Link(
        public val name: String,
    ) : Where {
        override fun equals(other: Any?): Boolean = other is Link && other.name == name

        override fun hashCode(): Int = name.hashCode()

        override fun toString(): String = name
    }

    /** Stream [id] of [link]. */
    public class Stream(
        public val link: Link,
        public val id: Long,
    ) : Where {
        override fun equals(other: Any?): Boolean = other is Stream && other.link == link && other.id == id

        override fun hashCode(): Int = 31 * link.hashCode() + id.hashCode()

        override fun toString(): String = "$link/s$id"
    }

    /** The server bound to [port]. */
    public class Server(
        public val port: Int,
    ) : Where {
        override fun equals(other: Any?): Boolean = other is Server && other.port == port

        override fun hashCode(): Int = port

        override fun toString(): String = "server:$port"
    }

    /** A pool of threads, by [name]. */
    public class Pool(
        public val name: String,
    ) : Where {
        override fun equals(other: Any?): Boolean = other is Pool && other.name == name

        override fun hashCode(): Int = name.hashCode()

        override fun toString(): String = "pool:$name"
    }

    /** A session, by the [name] its events share (`session#3`). */
    public class Session(
        public val name: String,
    ) : Where {
        override fun equals(other: Any?): Boolean = other is Session && other.name == name

        override fun hashCode(): Int = name.hashCode()

        override fun toString(): String = name
    }

    /** The device's network, as a monitor sees it. */
    public object Network : Where {
        override fun toString(): String = "network"
    }

    /** The observer's own delivery. */
    public object Delivery : Where {
        override fun toString(): String = "delivery"
    }
}

/** [count] events were dropped because this observer's lane was full: it was slower than what it observes. */
@ExperimentalSansIoApi
public class Dropped internal constructor(
    public val count: Long,
) : Fact() {
    override val level: Level get() = Level.Warning
    override val at: Where get() = Where.Delivery

    override fun write(out: FactWriter): Unit = out.put("count", count)

    override fun equals(other: Any?): Boolean = other is Dropped && other.count == count

    override fun hashCode(): Int = count.hashCode()
}

/** What a session's observer sees. */
@ExperimentalSansIoApi
public sealed interface SessionObserved :
    Observed,
    SessionTraced

/** The session's [state] changed. A session that ended for good is a [Level.Warning] when it gave up, else [Level.Info]. */
@ExperimentalSansIoApi
public class SessionChanged internal constructor(
    public val state: SessionState,
    override val at: Where,
) : Fact(),
    SessionObserved {
    override val level: Level
        get() =
            when (state) {
                is SessionState.Waiting -> Level.Warning
                is SessionState.Idle, is SessionState.Connecting, is SessionState.Live, is SessionState.Closing,
                is SessionState.Closed,
                -> Level.Info
            }

    override fun write(out: FactWriter): Unit = out.put("state", state)
}

/**
 * Whether a connection, server or session tells an observer or a trace anything: [Off] (neither, one type check at each
 * edge) or [On], offering to the config's [ObserverLane]. Runtimes read it; apps use `withObserver` and `withTrace`.
 */
@ExperimentalSansIoApi
public sealed class Watch {
    /** Nothing is told: no event is built, no clock is read. */
    public object Off : Watch() {
        override fun toString(): String = "Watch.Off"
    }

    /** Events go to [lane], made as [disclosure] says. */
    public class On(
        public val lane: ObserverLane,
        public val disclosure: Disclosure = Disclosure.Default,
    ) : Watch() {
        override fun toString(): String = "Watch.On(${lane.observer})"
    }

    /** This watch with its facts made as [disclosure] says; [Off] stays [Off]. */
    public fun disclosing(disclosure: Disclosure): Watch =
        when (this) {
            is Off -> this
            is On -> On(lane, disclosure)
        }

    public companion object {
        /**
         * [observer]'s watch: [Off] for [Observer.None] and no [trace], else a new lane started by [drains] that also keeps
         * the notable facts of [trace]'s layers.
         */
        public fun of(
            observer: Observer,
            drains: DrainStart,
            disclosure: Disclosure = Disclosure.Default,
            trace: Trace = Trace.Off,
        ): Watch =
            if (observer === Observer.None && trace === Trace.Off) {
                Off
            } else {
                On(ObserverLane(observer, drains, trace = trace), disclosure)
            }
    }
}

/**
 * Tells this watch's observer what [make] builds, a fact made through the watch's [Disclosure]; with [Watch.Off] nothing
 * is built.
 */
@ExperimentalSansIoApi
public inline fun Watch.tell(make: Disclosure.() -> Fact) {
    if (this is Watch.On) {
        val fact = disclosure.make()
        fact.disclosedBy(disclosure)
        lane.offer(fact)
    }
}
