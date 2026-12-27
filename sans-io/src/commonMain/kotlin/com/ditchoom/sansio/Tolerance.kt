package com.ditchoom.sansio

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.End

/**
 * A rule of a protocol a peer can break, as the protocol's own typed leaf: the key of everything about that rule
 * (the end it causes, the conformance row that pins it, the fault a test peer injects, the leniency that bends it).
 * Each protocol declares one sealed `V : Violation`; a leaf is an [End.Violated], so a refused rule ends the link as such.
 *
 * A protocol author or a test kit on top of this library implements this interface (each protocol declares its own), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
public interface Violation : End.Violated

/**
 * Marks a leaf of the protocol's [Violation] type [V] as relaxable: an app may [Tolerance.tolerate] it. A rule whose
 * failure is a security hole does not implement this, so tolerating it is a compile error. Only a leaf that is a
 * singleton (an `object`) may implement it: the machine tells it by identity, with no allocation; what differs between
 * two occurrences goes to the observer through the `detail` of [PeerRules.tolerated].
 *
 * A protocol does not write `Tolerable<MqttViolation>` on each leaf: it declares one alias interface
 * (`interface MqttTolerable : MqttViolation, Tolerable<MqttViolation>`) and its relaxable leaves are `object X : MqttTolerable`.
 * (Kotlin allows no second bound beside a bound that is a type parameter, so `T : V, T : Tolerable` is not expressible.)
 *
 * A protocol author or a test kit on top of this library implements this interface (a protocol marks its relaxable leaves), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
public interface Tolerable<V : Violation>

/**
 * What a protocol declares about its [Violation] type, for its ledger and its typed test peer: [leaves] holds one
 * instance of every leaf, [tolerable] those an app may relax (each needs a lenient column), and [provoke] the bytes
 * that break one.
 *
 * A protocol author or a test kit on top of this library implements this interface (each protocol declares its own), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
public interface Conformance<V : Violation> {
    public val protocol: String

    /** One instance of every leaf of [V]: what a ledger checks has a row. */
    public val leaves: List<V>

    /** The leaves an app may relax: what needs a lenient column. */
    public val tolerable: List<V> get() = leaves.filter { it is Tolerable<*> }

    /** What a peer sends to break [leaf]: [Provocation.Bytes], or [Provocation.NotByBytes] when no byte sequence alone breaks it (state, timing). */
    public fun provoke(leaf: V): Provocation = Provocation.NotByBytes
}

/** How a typed test peer breaks a rule: with bytes, or not at all by bytes. */
@ExperimentalSansIoApi
public sealed interface Provocation {
    /** The server bytes that break the rule, as the peer sends them. */
    public class Bytes(
        public val bytes: ReadBuffer,
    ) : Provocation

    /** No byte sequence alone breaks the rule: it needs state or timing, so a table row or a machine test drives it. */
    public object NotByBytes : Provocation {
        override fun toString(): String = "Provocation.NotByBytes"
    }
}

/**
 * The violations an app has chosen to tolerate; strict ([none]) by default. Type-checked: a `Tolerance<WsViolation>`
 * takes only leaves that are `Tolerable<WsViolation>`. Immutable; an app holds it inside a [PeerPolicy].
 */
@ExperimentalSansIoApi
public class Tolerance<V : Violation> private constructor(
    private val held: Array<Violation>,
) {
    /** This and [leaf]. Only a [Tolerable] leaf of this protocol type-checks. */
    public fun <T> tolerate(leaf: T): Tolerance<V> where T : Tolerable<V>, T : Violation =
        if (allows(leaf)) this else Tolerance(held + leaf)

    /** This and everything [other] tolerates. */
    public operator fun plus(other: Tolerance<V>): Tolerance<V> =
        when {
            other.held.isEmpty() -> this
            held.isEmpty() -> other
            else -> {
                var out = this
                for (leaf in other.held) if (!out.allows(leaf)) out = Tolerance(out.held + leaf)
                out
            }
        }

    /** Whether [leaf] is tolerated. By identity over a handful of entries: no allocation. */
    public fun allows(leaf: Violation): Boolean {
        for (i in held.indices) if (held[i] === leaf) return true
        return false
    }

    /** The tolerated leaves, for a ledger or a log line. */
    public val leaves: List<Violation> get() = held.asList()

    override fun toString(): String = if (held.isEmpty()) "Tolerance.None" else "Tolerance(${held.joinToString { it.path }})"

    public companion object {
        private val Strict = Tolerance<Violation>(emptyArray())

        /** Nothing tolerated: the default. */
        @Suppress("UNCHECKED_CAST")
        public fun <V : Violation> none(): Tolerance<V> = Strict as Tolerance<V>
    }
}

/**
 * A [Tolerable] rule the peer broke, that this side let pass by the app's [Tolerance]. Level [Level.Warning]: the link
 * carries on. [detail] is what differs in this occurrence (the packet id, the byte offset), built only because an
 * observer watches. A check the app skipped (nothing was inspected) is not reported, since nothing was seen.
 */
@ExperimentalSansIoApi
public class PeerRuleTolerated
    @PublishedApi
    internal constructor(
        public val rule: Violation,
        override val at: Where,
        public val detail: Shown,
    ) : Fact() {
        override val level: Level get() = Level.Warning

        override fun equals(other: Any?): Boolean =
            other is PeerRuleTolerated && other.rule === rule && other.at == at && other.detail == detail

        override fun hashCode(): Int = 31 * (31 * rule.hashCode() + at.hashCode()) + detail.hashCode()

        override fun write(out: FactWriter) {
            out.put("rule", Shown(rule.path))
            if (detail.text.isNotEmpty()) out.put("detail", detail)
        }
    }

/**
 * The one slot a protocol's settings hold for how it treats a peer: what the app [tolerance] allows, and the [observer]
 * told of each rule let pass. Every protocol (MQTT, WebSocket, and any later one) builds its rules from this, so none
 * has its own `copy()` chain of leniency flags. Strict, telling nobody, by default.
 *
 * ```
 * val settings = MqttSettings.Default.tolerate(LateDuplicateAck).observedBy(log)
 * ```
 */
@ExperimentalSansIoApi
public class PeerPolicy<V : Violation>(
    public val tolerance: Tolerance<V>,
    public val observer: Observer,
) {
    /** This policy, also tolerating [leaf]. Only a [Tolerable] leaf of this protocol type-checks. */
    public fun <T> tolerate(leaf: T): PeerPolicy<V> where T : Tolerable<V>, T : Violation = PeerPolicy(tolerance.tolerate(leaf), observer)

    /** This policy, telling [observer] as well as the one it has. */
    public fun withObserver(observer: Observer): PeerPolicy<V> = PeerPolicy(tolerance, this.observer + observer)

    /** The rules a machine asks, with facts told to this policy's [observer] by a lane [drains] starts; [at] is the link they are about. */
    public fun rules(
        at: Where,
        drains: DrainStart,
    ): PeerRules<V> = PeerRules(tolerance, Watch.of(observer, drains), at)

    override fun toString(): String = "PeerPolicy($tolerance, $observer)"

    public companion object {
        /** Nothing tolerated and nobody told: what every settings class defaults to. */
        public fun <V : Violation> strict(): PeerPolicy<V> = PeerPolicy(Tolerance.none(), Observer.None)
    }
}

/**
 * What a machine asks when a peer broke a rule: [tolerated] is true when the app tolerates that leaf, and tells the
 * observer. Built once per session from a [PeerPolicy]. Asking allocates nothing when nobody observes, and nothing at
 * all, observed or not, for a rule with no per-occurrence detail: the fact is prebuilt. With a `detail` the fact is
 * built per occurrence, and only when an observer watches.
 */
@ExperimentalSansIoApi
public class PeerRules<V : Violation>(
    @PublishedApi internal val tolerance: Tolerance<V>,
    @PublishedApi internal val watch: Watch,
    @PublishedApi internal val where: Where,
) {
    private val bare: Array<PeerRuleTolerated> = Array(tolerance.leaves.size) { PeerRuleTolerated(tolerance.leaves[it], where, Shown("")) }

    /** True, after telling the observer, when [leaf] is tolerated: the machine then carries on instead of ending the link. */
    public fun <T> tolerated(leaf: T): Boolean where T : Tolerable<V>, T : Violation {
        for (i in bare.indices) {
            if (bare[i].rule === leaf) {
                val fact = bare[i]
                watch.tell { fact }
                return true
            }
        }
        return false
    }

    /**
     * As [tolerated], and the fact names this occurrence: [detail] (the packet id, the byte offset) runs only when an
     * observer watches. Inline, so what it captures costs nothing when nobody does.
     */
    public inline fun <T> tolerated(
        leaf: T,
        detail: () -> Shown,
    ): Boolean where T : Tolerable<V>, T : Violation {
        if (!tolerance.allows(leaf)) return false
        watch.tell { PeerRuleTolerated(leaf, where, detail()) }
        return true
    }

    public companion object {
        /** Strict, telling nobody. */
        public fun <V : Violation> strict(): PeerRules<V> = PeerRules(Tolerance.none(), Watch.Off, Where.Delivery)
    }
}
