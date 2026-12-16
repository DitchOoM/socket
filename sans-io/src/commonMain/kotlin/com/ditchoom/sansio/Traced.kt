package com.ditchoom.sansio

/**
 * Any fact a [Recorder] can keep. [Observed] extends it: a notable fact, with a level, that an [Observer] is told. A fact
 * that is only traced (every chunk, every turn) is a [TraceFact]: it can reach a recorder asked for its layer, and no
 * observer, so a per-packet fact cannot flood a log.
 */
@ExperimentalSansIoApi
public interface Traced {
    /** What it happened to. */
    public val at: Where
}

/**
 * A fact that exists only inside a trace you asked for. Like [Fact], it does not write its own text: [toString] is final
 * and goes through [write], which accepts no plain `String`.
 *
 * ```
 * class LineIn(override val at: Where, val size: Int) : TraceFact(), ChatTraced {
 *     override fun write(out: FactWriter) = out.put("size", size)
 * }
 * ```
 */
@ExperimentalSansIoApi
public abstract class TraceFact : Traced {
    private var disclosure: Disclosure = Disclosure.Default

    /** Hands each part of this fact to [out], in the order they read. */
    public abstract fun write(out: FactWriter)

    internal fun disclosedBy(by: Disclosure) {
        disclosure = by
    }

    final override fun toString(): String {
        val line =
            StringBuilder()
                .append(at)
                .append(' ')
                .append(this::class.simpleName ?: "TraceFact")
                .append('(')
        write(LineWriter(line, disclosure))
        return line.append(')').toString()
    }
}

/** Makes [fact] print as [by] says; a fact made anywhere else prints as [Disclosure.Default]. */
@PublishedApi
@ExperimentalSansIoApi
internal fun disclosed(
    fact: Traced,
    by: Disclosure,
) {
    when (fact) {
        is Fact -> fact.disclosedBy(by)
        is TraceFact -> fact.disclosedBy(by)
        else -> Unit
    }
}

/**
 * One layer's facts, or several: what a [Recorder] is asked to keep ([TraceOf], and `a + b`). A layer shows its own
 * facts only; the layer below is added by name.
 */
@ExperimentalSansIoApi
public sealed interface TraceLayers {
    /** Whether [fact] belongs to one of these layers. */
    public fun covers(fact: Traced): Boolean

    /** Whether [of] is one of these layers: what a trace point asks before it builds its fact. */
    public fun includes(of: TraceOf<*>): Boolean

    /** These layers and [other]'s. */
    public operator fun plus(other: TraceLayers): TraceLayers = Several(partsOf() + other.partsOf())
}

private fun TraceLayers.partsOf(): List<TraceOf<*>> =
    when (this) {
        is TraceOf<*> -> listOf(this)
        is Several -> all
    }

/**
 * One layer of facts: everything its parent type [T] covers, notable facts and trace-only facts alike. Made once by
 * [traceOf], held by the layer (`Tcp.Everything`, `Sessions.Everything`), compared by identity.
 */
@ExperimentalSansIoApi
public class TraceOf<T : Traced>
    @PublishedApi
    internal constructor(
        private val name: String,
        private val covered: (Traced) -> Boolean,
    ) : TraceLayers {
        override fun covers(fact: Traced): Boolean = covered(fact)

        override fun includes(of: TraceOf<*>): Boolean = of === this

        override fun toString(): String = "TraceOf($name)"
    }

private class Several(
    val all: List<TraceOf<*>>,
) : TraceLayers {
    private val layers: Array<TraceOf<*>> = all.toTypedArray()

    override fun covers(fact: Traced): Boolean {
        for (layer in layers) if (layer.covers(fact)) return true
        return false
    }

    override fun includes(of: TraceOf<*>): Boolean {
        for (layer in layers) if (layer === of) return true
        return false
    }

    override fun toString(): String = all.joinToString(" + ")
}

/** The layer of every fact that is a [T]: `val Everything: TraceOf<ChatTraced> = traceOf()`. */
@ExperimentalSansIoApi
public inline fun <reified T : Traced> traceOf(): TraceOf<T> = TraceOf(T::class.simpleName ?: "Traced") { it is T }

/**
 * Whether a connection, server or session keeps its facts in a [Recorder]: [Off] (one type check at each trace point,
 * nothing built, no clock read) or [On]. Runtimes read it; apps use `withTrace`.
 */
@ExperimentalSansIoApi
public sealed class Trace {
    /** Keeps nothing. The default. */
    public object Off : Trace() {
        override fun toString(): String = "Trace.Off"
    }

    /** Keeps the facts of [layers] in [recorder], each stamped by [clock] and made as [disclosure] says. */
    public class On internal constructor(
        public val layers: TraceLayers,
        public val recorder: Recorder<*>,
        public val clock: Clock,
        public val disclosure: Disclosure,
    ) : Trace() {
        override fun toString(): String = "Trace.On($layers)"
    }

    /** This trace with its facts made as [disclosure] says; [Off] stays [Off]. */
    public fun disclosing(disclosure: Disclosure): Trace =
        when (this) {
            is Off -> this
            is On -> On(layers, recorder, clock, disclosure)
        }

    /** This trace stamping on [clock]; [Off] stays [Off]. */
    public fun timedBy(clock: Clock): Trace =
        when (this) {
            is Off -> this
            is On -> On(layers, recorder, clock, disclosure)
        }

    /** Keeps [fact], a notable one told elsewhere, when its layers cover it. Never throws, never waits. */
    @PublishedApi
    internal fun keep(fact: Traced) {
        if (this is On && layers.covers(fact)) recorder.add(clock.now(), fact)
    }

    public companion object {
        /** [layers] kept in [recorder], stamped by [clock]. */
        public fun of(
            layers: TraceLayers,
            recorder: Recorder<*>,
            clock: Clock,
            disclosure: Disclosure = Disclosure.Default,
        ): Trace = On(layers, recorder, clock, disclosure)
    }
}

/**
 * Keeps what [make] builds when this trace includes layer [of]; with [Trace.Off], or a trace without [of], nothing is
 * built and no clock is read.
 */
@ExperimentalSansIoApi
public inline fun <T : Traced> Trace.tell(
    of: TraceOf<T>,
    make: Disclosure.() -> T,
) {
    if (this is Trace.On && layers.includes(of)) {
        val fact = disclosure.make()
        disclosed(fact, disclosure)
        recorder.add(clock.now(), fact)
    }
}
