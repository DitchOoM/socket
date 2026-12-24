package com.ditchoom.sansio

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.LossCause
import kotlin.jvm.JvmInline

/**
 * Sees what connections, servers and sessions did: one [Observed] fact at a time, in the order they happened. It comes
 * with a config (`TransportConfig.observe`), never attached to a live connection. It runs on its own delivery job:
 * never on a connection's loop, never on the caller, never on a main thread, and never concurrently with itself. It
 * cannot change or veto anything. What it throws is not caught: it reaches that thread's uncaught handler with its own
 * stack trace (on Android, a crash).
 *
 * ```
 * val log = Observer { e -> logger.log("$e") }
 * val config = TransportConfig.Default.observe(AllLayers.Info, log + metrics)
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
 * One fact an [Observer] is told or a [Recorder] keeps; every implementation is a [Fact] (the build checks it), whose
 * text goes through a [FactWriter]. Open: each layer adds one sealed parent of its own (`SocketObserved`, `QuicObserved`,
 * `NetworkObserved`, [SessionObserved]) and a [Layer] that names it, so an app's `when` matches the layer it cares about.
 */
@ExperimentalSansIoApi
public interface Observed {
    /** What it happened to. */
    public val at: Where

    /** How much it matters: derived from the fact, never stored beside it. */
    public val level: Level

    /** Which pass of the loop or session lane made it, or [Pass.Elsewhere]: told by type, never by a number that means "none". */
    public val pass: Pass
}

/**
 * How much a fact matters, and how much of a layer an `observe` call asks for. Each level includes the ones after it:
 * [Debug] is everything (every read, write, packet and message), [Info] is what happened as it should, [Warning] and
 * [Problem] are what did not.
 */
@ExperimentalSansIoApi
@JvmInline
public value class Level private constructor(
    private val rank: Int,
) : Comparable<Level> {
    override fun compareTo(other: Level): Int = rank.compareTo(other.rank)

    override fun toString(): String =
        when (rank) {
            0 -> "Debug"
            1 -> "Info"
            2 -> "Warning"
            else -> "Problem"
        }

    public companion object {
        /** Every read, write, packet and message: what only a recorder or a patient logger asks for. */
        public val Debug: Level = Level(0)

        /** It happened as it should: a connect, a clean end. */
        public val Info: Level = Level(1)

        /** Something degraded and the library coped: a lost link, a held step, dropped events. */
        public val Warning: Level = Level(2)

        /** Something is wrong: a handler or our own machinery threw, a peer broke its protocol. */
        public val Problem: Level = Level(3)
    }
}

/** What a fact happened to. */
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
public sealed interface SessionObserved : Observed

/** Whether [this] came of a server that was not trusted: its facts say so, or a recording kept that another network may answer. */
private val Failure.isDistrust: Boolean
    get() =
        when (this) {
            is FailureFacts -> cause === FailureFacts.Cause.Trust
            is BudgetSpent -> last.isDistrust
            is End.Lost ->
                when (val why = cause) {
                    is LossCause.Failed -> why.failure.isDistrust
                    LossCause.Unnamed -> false
                }
            else -> needsAnotherNetwork
        }

/**
 * The session's [state] changed. A wait to dial again is a [Level.Warning]. A wait or an end because the server's certificate was not trusted
 * is a [Level.Problem], every time: a login page of the network looks the same as an attack. Any other change is [Level.Info].
 */
@ExperimentalSansIoApi
public class SessionChanged internal constructor(
    public val state: SessionState,
    override val at: Where,
) : Fact(),
    SessionObserved {
    override val level: Level
        get() =
            when (state) {
                is SessionState.Waiting -> if (state.last.isDistrust) Level.Problem else Level.Warning
                is SessionState.Closed -> if (state.last.isDistrust) Level.Problem else Level.Info
                is SessionState.Idle, is SessionState.Connecting, is SessionState.Live, is SessionState.Closing -> Level.Info
            }

    override fun write(out: FactWriter): Unit = out.put("state", state)
}

/**
 * Whether a connection, server or session tells anything: [Off] (nothing, one type check at each edge) or [On], offering
 * to every `observe` call's destination. Runtimes read it; apps use `TransportConfig.observe`.
 */
@ExperimentalSansIoApi
public sealed class Watch {
    /** Nothing is told: no fact is built, no clock is read. */
    public object Off : Watch() {
        override fun toString(): String = "Watch.Off"
    }

    /**
     * Facts go to [routes], each with the layers and levels it asked for, made as [disclosure] says. A route to a live
     * observer has its own bounded queue and its own worker; a route to a recorder writes where the fact happens.
     */
    public class On internal constructor(
        private val routes: Array<Route>,
        public val disclosure: Disclosure,
    ) : Watch() {
        /** Whether some route takes a fact of [layer] at [level]: what a trace point asks before it builds the fact. */
        public fun wants(
            layer: Layer<*>,
            level: Level,
        ): Boolean {
            for (route in routes) if (route.selection.wants(layer, level)) return true
            return false
        }

        /**
         * Tells every route whose selection admits [fact]: any thread, never blocks. A fact that is [HoldsBytes] is the
         * caller's to release if no recorder keeps it.
         */
        public fun offer(fact: Fact) {
            for (route in routes) if (route.selection.admits(fact)) route.sink.accept(fact)
        }

        /** This watch with its facts made as [disclosure] says; the routes, and so their queues, are the same. */
        public fun withDisclosure(disclosure: Disclosure): On = On(routes, disclosure)

        /** The destinations of this watch's routes, in the order `observe` was called: an [Observer] or a [Recorder]. */
        internal fun destinations(): List<Any> = routes.map { it.sink.destination }

        override fun toString(): String = "Watch.On(${routes.joinToString { "${it.selection} -> ${it.sink.destination}" }})"
    }

    /** This watch with its facts made as [disclosure] says; [Off] stays [Off]. */
    public fun disclosing(disclosure: Disclosure): Watch =
        when (this) {
            is Off -> this
            is On -> withDisclosure(disclosure)
        }

    public companion object {
        /**
         * [observer]'s watch of every fact told to it: [Off] for [Observer.None], else a new lane started by [drains].
         */
        public fun of(
            observer: Observer,
            drains: DrainStart,
            disclosure: Disclosure = Disclosure.Default,
        ): Watch =
            if (observer === Observer.None) {
                Off
            } else {
                On(arrayOf(Route(AllLayers.Debug, Sink.Live(ObserverLane(observer, drains)))), disclosure)
            }

        /**
         * The watch of [observations], in order: [Off] for none. Each live one gets a lane of its own started by [drains];
         * each kept one stamps its facts on [clock].
         */
        public fun of(
            observations: List<Observation>,
            drains: DrainStart,
            clock: Clock,
            disclosure: Disclosure = Disclosure.Default,
        ): Watch {
            if (observations.isEmpty()) return Off
            val routes =
                Array(observations.size) { i ->
                    when (val o = observations[i]) {
                        is Observation.Live -> Route(o.layers, Sink.Live(ObserverLane(o.observer, drains)))
                        is Observation.Kept -> Route(o.layers, Sink.Kept(o.recorder, clock))
                    }
                }
            return On(routes, disclosure)
        }
    }
}

/** What one `observe` call asked for: [layers], and where they go. */
@ExperimentalSansIoApi
public sealed class Observation(
    public val layers: Selection,
) {
    /** [layers] told live to [observer], on its own worker. */
    public class Live(
        layers: Selection,
        public val observer: Observer,
    ) : Observation(layers) {
        override fun toString(): String = "$layers -> $observer"
    }

    /** [layers] kept in [recorder]. */
    public class Kept(
        layers: Selection,
        public val recorder: Recorder<*>,
    ) : Observation(layers) {
        override fun toString(): String = "$layers -> $recorder"
    }
}

internal class Route(
    val selection: Selection,
    val sink: Sink,
)

internal sealed interface Sink {
    val destination: Any

    fun accept(fact: Fact)

    class Live(
        private val lane: ObserverLane,
    ) : Sink {
        override val destination: Any get() = lane.observer

        override fun accept(fact: Fact) = lane.offer(fact)
    }

    class Kept(
        private val recorder: Recorder<*>,
        private val clock: Clock,
    ) : Sink {
        override val destination: Any get() = recorder

        override fun accept(fact: Fact) = recorder.add(clock.now(), fact)
    }
}

/**
 * Tells this watch what [make] builds, a fact made through the watch's [Disclosure], to every route that admits it; with
 * [Watch.Off] nothing is built. For a notable fact, which each route admits or not by the fact's own layer and level once it
 * is built; a Debug fact uses the form that names its layer and level and is not built when nobody asks for it.
 */
@ExperimentalSansIoApi
public inline fun Watch.tell(make: Disclosure.() -> Fact) {
    if (this is Watch.On) {
        val fact = disclosure.make()
        fact.disclosedBy(disclosure)
        offer(fact)
    }
}

/**
 * Tells this watch what [make] builds when some route takes a fact of [layer] at [level]: with [Watch.Off], or with no
 * route that takes it, nothing is built and no clock is read, so a Debug fact costs one check. [level] is the highest level the
 * fact can have: a fact whose level depends on its content passes the most severe one it can be, so it is built when some route
 * could take it, and each route filters by the fact's own [Observed.level] once it is built.
 */
@ExperimentalSansIoApi
public inline fun Watch.tell(
    of: Layer<*>,
    level: Level,
    make: Disclosure.() -> Fact,
) {
    if (this is Watch.On && wants(of, level)) {
        val fact = disclosure.make()
        fact.disclosedBy(disclosure)
        offer(fact)
    }
}

/**
 * As the form that names a layer, and the fact is made on the lane that counts its passes in [passes]: it carries that
 * pass's number.
 */
@ExperimentalSansIoApi
public inline fun Watch.tell(
    of: Layer<*>,
    level: Level,
    passes: PassCounter,
    make: Disclosure.() -> Fact,
) {
    if (this is Watch.On && wants(of, level)) {
        val fact = disclosure.make()
        fact.disclosedBy(disclosure)
        fact.madeOnPass(passes.current)
        offer(fact)
    }
}
