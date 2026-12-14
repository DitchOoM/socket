package com.ditchoom.sansio

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.End

/**
 * A rule of a protocol a peer can break, as the protocol's own typed leaf: the key of everything about that rule
 * (the end it causes, the conformance row that pins it, the fault a test peer injects, the leniency that bends it).
 * Each protocol declares one sealed `V : Violation`; a leaf is a [End.Violated], so a refused rule ends the link as such.
 */
@ExperimentalSansIoApi
public interface Violation : End.Violated

/**
 * Marks a leaf of the protocol's [Violation] type [V] as relaxable: an app may [Tolerance.tolerate] it. A rule whose
 * failure is a security hole does not implement this, so tolerating it is a compile error. Only a leaf that is a
 * singleton (an `object`) may implement it: the machine tells it by identity, with no allocation. It names [V] because
 * Kotlin allows no second bound beside a bound that is a type parameter (`T : V, T : Tolerable` does not compile).
 */
@ExperimentalSansIoApi
public interface Tolerable<V : Violation>

/**
 * What a protocol declares about its [Violation] type: the one interface a protocol implements for the conformance
 * tables, the test kit and leniency to share. [leaves] holds one instance of every leaf.
 */
@ExperimentalSansIoApi
public interface Conformance<V : Violation> {
    public val protocol: String

    /** One instance of every leaf of [V]: what a ledger checks has a row. */
    public val leaves: List<V>

    /** The leaves an app may relax: what needs a lenient column. */
    public val tolerable: List<V> get() = leaves.filter { it is Tolerable<*> }

    /** The bytes a peer sends to break [leaf], or null when no byte sequence alone breaks it (state, timing). */
    public fun provoke(leaf: V): ReadBuffer? = null
}

/**
 * The violations an app has chosen to tolerate; strict ([None]) by default. Type-checked: a `Tolerance<WsViolation>`
 * takes only leaves that are `Tolerable<WsViolation>`. Composes as an [Observer] does: [None] and [plus].
 *
 * ```
 * val lenient = WsSettings.Default.tolerate(WsViolation.InvalidUtf8)
 * ```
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
                for (leaf in other.held) if (!allows(leaf)) out = Tolerance(out.held + leaf)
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

    internal fun at(index: Int): Violation = held[index]

    internal val size: Int get() = held.size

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
 * carries on. A check the app skipped (nothing was inspected) is not reported, since nothing was seen.
 */
@ExperimentalSansIoApi
public class PeerRuleTolerated internal constructor(
    public val rule: Violation,
    override val at: Where,
) : Observed {
    override val level: Level get() = Level.Warning

    override fun equals(other: Any?): Boolean = other is PeerRuleTolerated && other.rule === rule && other.at == at

    override fun hashCode(): Int = 31 * rule.hashCode() + at.hashCode()

    override fun toString(): String = "$level $at PeerRuleTolerated(${rule.path})"
}

/**
 * What a machine asks when a peer broke a rule: [tolerated] is true when the app tolerates that leaf, and tells the
 * observer. Built once per session; the facts are built then, so a tolerated check allocates nothing, observed or not.
 */
@ExperimentalSansIoApi
public class PeerRules<V : Violation>(
    private val tolerance: Tolerance<V>,
    private val watch: Watch,
    at: Where,
) {
    private val facts: Array<PeerRuleTolerated> = Array(tolerance.size) { PeerRuleTolerated(tolerance.at(it), at) }

    /** True, after telling the observer, when [leaf] is tolerated: the machine then carries on instead of ending the link. */
    public fun <T> tolerated(leaf: T): Boolean where T : Tolerable<V>, T : Violation {
        for (i in facts.indices) {
            if (facts[i].rule === leaf) {
                val fact = facts[i]
                watch.tell { fact }
                return true
            }
        }
        return false
    }

    public companion object {
        /** Strict, telling nobody. */
        public fun <V : Violation> strict(): PeerRules<V> = PeerRules(Tolerance.none(), Watch.Off, Where.Delivery)
    }
}
