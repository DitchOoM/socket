package com.ditchoom.sansio

/**
 * One layer of facts, named by its sealed type [T]: `Tcp`, `Sessions`, `Http3`, or your own. It answers the four levels, each a
 * [Selection] for an `observe` call, and it types what a recording reads back:
 *
 * ```
 * object Chat : Layer<ChatObserved>("Chat", { it is ChatObserved })
 *
 * config.observe(Chat.Debug + Tcp.Warning, recorder)
 * val facts: List<Recorded<ChatObserved>> = recorder.recording().of(Chat)
 * ```
 *
 * A layer shows its own facts only; the layer below is added by name.
 */
@ExperimentalSansIoApi
public abstract class Layer<T : Observed> protected constructor(
    private val name: String,
    private val covered: (Observed) -> Boolean,
) {
    /** Whether [fact] belongs to this layer. */
    public fun covers(fact: Observed): Boolean = covered(fact)

    /** Everything this layer tells: every read, write, packet and message, and all the levels after. */
    public val Debug: Selection get() = Selection.of(this, Level.Debug)

    /** What happened as it should, and what did not. */
    public val Info: Selection get() = Selection.of(this, Level.Info)

    /** What degraded or broke. */
    public val Warning: Selection get() = Selection.of(this, Level.Warning)

    /** What is wrong. */
    public val Problem: Selection get() = Selection.of(this, Level.Problem)

    /** This layer at [level]. */
    public fun at(level: Level): Selection = Selection.of(this, level)

    override fun toString(): String = name
}

/** Every layer there is, at one level: `AllLayers.Info`. A layer named beside it with a more detailed level still shows more. */
@ExperimentalSansIoApi
public object AllLayers {
    public val Debug: Selection = Selection.of(EveryLayer, Level.Debug)
    public val Info: Selection = Selection.of(EveryLayer, Level.Info)
    public val Warning: Selection = Selection.of(EveryLayer, Level.Warning)
    public val Problem: Selection = Selection.of(EveryLayer, Level.Problem)

    /** Every layer at [level]. */
    public fun at(level: Level): Selection = Selection.of(EveryLayer, level)

    override fun toString(): String = "AllLayers"
}

/**
 * What an `observe` call asks to see: layers, each at its own level. `Tcp.Debug + Http3.Warning` is Tcp in full and Http3's
 * warnings and problems. A layer below is never included unless named. A layer named twice has one meaning: the more detailed
 * of its levels, so `Tcp.Info + Tcp.Debug` is `Tcp.Debug`.
 */
@ExperimentalSansIoApi
public class Selection private constructor(
    private val layers: Array<Layer<*>>,
    private val levels: Array<Level>,
) {
    /** These layers and [other]'s, a layer named in both at the more detailed level. */
    public operator fun plus(other: Selection): Selection {
        val ls = ArrayList<Layer<*>>(layers.size + other.layers.size)
        val vs = ArrayList<Level>(layers.size + other.layers.size)
        for (i in layers.indices) {
            ls.add(layers[i])
            vs.add(levels[i])
        }
        for (i in other.layers.indices) {
            val at = ls.indexOfFirst { it === other.layers[i] }
            if (at < 0) {
                ls.add(other.layers[i])
                vs.add(other.levels[i])
            } else if (other.levels[i] < vs[at]) {
                vs[at] = other.levels[i]
            }
        }
        return Selection(ls.toTypedArray(), vs.toTypedArray())
    }

    /** Whether this selection takes [fact]: its layer is named, and the fact's own level is at or above the one named. */
    public fun admits(fact: Observed): Boolean {
        for (i in layers.indices) {
            val layer = layers[i]
            if ((layer === EveryLayer || layer.covers(fact)) && fact.level >= levels[i]) return true
        }
        return false
    }

    /** Whether this selection takes a fact of [layer] at [level]: what a trace point asks before it builds the fact. */
    public fun wants(
        layer: Layer<*>,
        level: Level,
    ): Boolean {
        for (i in layers.indices) {
            val named = layers[i]
            if ((named === EveryLayer || named === layer) && level >= levels[i]) return true
        }
        return false
    }

    /** The level this selection names [layer] at, the more detailed of its own and [AllLayers]', or [whenNotNamed] when it is not named. */
    public fun levelOf(
        layer: Layer<*>,
        whenNotNamed: Level,
    ): Level {
        var best = whenNotNamed
        var named = false
        for (i in layers.indices) {
            val at = layers[i]
            if ((at === EveryLayer || at === layer) && (!named || levels[i] < best)) {
                best = levels[i]
                named = true
            }
        }
        return best
    }

    override fun toString(): String = layers.indices.joinToString(" + ") { i -> "${layers[i]}.${levels[i]}" }

    internal companion object {
        fun of(
            layer: Layer<*>,
            level: Level,
        ): Selection = Selection(arrayOf(layer), arrayOf(level))
    }
}

/** The layer [AllLayers] names: it covers every fact. */
@OptIn(ExperimentalSansIoApi::class)
internal object EveryLayer : Layer<Observed>("AllLayers", { true })
