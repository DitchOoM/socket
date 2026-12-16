package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.quic.LossDetected
import com.ditchoom.quic.PathLabel
import com.ditchoom.quic.ProbeTimeout
import com.ditchoom.quic.Quic
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.PassCounter
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell

/**
 * What one connection tells the observer of its config: facts of the [Quic] layer, about [at]. [Off] tells nothing and is
 * shared: a place that could tell reads one flag, and no fact is built, no clock is read and nothing is allocated. On, each
 * flag says whether some route of the watch takes a fact of that level, so a Debug fact of a connection watched at Info is not
 * built either. A fact made while the connection's loop is inside it carries the loop's pass ([passes]); one made while a
 * caller is inside it says it was made elsewhere.
 */
internal class ConnFacts private constructor(
    private val watch: Watch,
    val at: Where.Link,
    private val passes: PassCounter?,
) {
    /** Whether some route takes a [Level.Debug] fact of the layer. */
    @JvmField
    val debug: Boolean = watch is Watch.On && watch.wants(Quic, Level.Debug)

    /** Whether some route takes a fact at [Level.Info] or above. */
    @JvmField
    val info: Boolean = watch is Watch.On && watch.wants(Quic, Level.Info)

    /** Whether some route takes a fact at [Level.Warning] or above. */
    @JvmField
    val warning: Boolean = watch is Watch.On && watch.wants(Quic, Level.Warning)

    /** Whether some route takes a fact of any level: one whose level depends on its content is built, and each route filters. */
    @JvmField
    val any: Boolean = watch is Watch.On && watch.wants(Quic, Level.Problem)

    private var probesTold = 0L
    private var lostTold = 0L

    /** Inside: the path's losses and probe expiries as of now; what grew since the last look is told once. */
    fun lossesSeen(
        lost: Long,
        probes: Long,
    ) {
        if (probes > probesTold) {
            val grew = probes - probesTold
            probesTold = probes
            info { ProbeTimeout(it, grew, probes) }
        }
        if (lost > lostTold) {
            val grew = lost - lostTold
            lostTold = lost
            info { LossDetected(it, grew, lost) }
        }
    }

    /** Whether some route takes a fact of [level]. */
    fun takes(level: Level): Boolean =
        when {
            level <= Level.Debug -> debug
            level <= Level.Info -> info
            level <= Level.Warning -> warning
            else -> any
        }

    /** The name this connection's facts carry, or none when it tells nothing. */
    val link: Where.Link? get() = if (watch is Watch.On) at else null

    /** Whether the loop, rather than a caller, is inside the connection: only the one inside sets it, so no race. */
    @JvmField
    var onLoop: Boolean = false

    /** Tells what [make] builds at [level], about this connection: the caller checked its flag. */
    inline fun tell(
        level: Level,
        make: Disclosure.(Where.Link) -> Fact,
    ) {
        val on = on() ?: return
        val pass = passes
        if (onLoop && pass != null) {
            on.tell(Quic, level, pass) { make(at) }
        } else {
            on.tell(Quic, level) { make(at) }
        }
    }

    /** Tells a fact made by a thread that is not the loop's (a handler lane): it carries no pass. */
    inline fun tellElsewhere(
        level: Level,
        make: Disclosure.(Where.Link) -> Fact,
    ) {
        val on = on() ?: return
        on.tell(Quic, level) { make(at) }
    }

    @PublishedApi
    internal fun on(): Watch.On? = watch as? Watch.On

    /** The stream [id] of this connection, as a fact names it. */
    fun stream(id: Long): Where.Stream = Where.Stream(at, id)

    companion object {
        val Off = ConnFacts(Watch.Off, Where.Link("off"), null)

        /** The facts of a connection named [at] under [watch], whose loop counts its passes in [passes]. */
        fun of(
            watch: Watch,
            at: Where.Link,
            passes: PassCounter,
        ): ConnFacts =
            when (watch) {
                Watch.Off -> Off
                is Watch.On -> ConnFacts(watch, at, passes)
            }
    }
}

/** Tells a [Level.Debug] fact of the connection, built only if a route takes it. */
internal inline fun ConnFacts.debug(make: Disclosure.(Where.Link) -> Fact) {
    if (debug) tell(Level.Debug, make)
}

/** Tells an [Level.Info] fact of the connection, built only if a route takes it. */
internal inline fun ConnFacts.info(make: Disclosure.(Where.Link) -> Fact) {
    if (info) tell(Level.Info, make)
}

/** Tells a fact of the connection whose level is [level], built only if a route takes that level. */
internal inline fun ConnFacts.leveled(
    level: Level,
    make: Disclosure.(Where.Link) -> Fact,
) {
    if (takes(level)) tell(level, make)
}

/** Tells a [Level.Warning] fact of the connection, built only if a route takes it. */
internal inline fun ConnFacts.warning(make: Disclosure.(Where.Link) -> Fact) {
    if (warning) tell(Level.Warning, make)
}

/**
 * Tells a fact of the connection whose level depends on its content: built when some route takes any level; each route
 * filters by the fact's own level once it is built.
 */
internal inline fun ConnFacts.told(make: Disclosure.(Where.Link) -> Fact) {
    if (any) tell(Level.Problem, make)
}

/** What a server tells the observer of its config, about the server [at]: its refusals and drops without a connection. */
internal class ServerFacts private constructor(
    private val watch: Watch,
    val at: Where.Server,
    private val passes: PassCounter?,
) {
    @JvmField
    val debug: Boolean = watch is Watch.On && watch.wants(Quic, Level.Debug)

    @JvmField
    val info: Boolean = watch is Watch.On && watch.wants(Quic, Level.Info)

    @JvmField
    val warning: Boolean = watch is Watch.On && watch.wants(Quic, Level.Warning)

    @JvmField
    val any: Boolean = watch is Watch.On && watch.wants(Quic, Level.Problem)

    fun takes(level: Level): Boolean =
        when {
            level <= Level.Debug -> debug
            level <= Level.Info -> info
            level <= Level.Warning -> warning
            else -> any
        }

    /** The server's loop makes every fact: each carries its pass. */
    inline fun tell(
        level: Level,
        make: Disclosure.(Where.Server) -> Fact,
    ) {
        val on = on() ?: return
        val pass = passes
        if (pass != null) on.tell(Quic, level, pass) { make(at) } else on.tell(Quic, level) { make(at) }
    }

    @PublishedApi
    internal fun on(): Watch.On? = watch as? Watch.On

    companion object {
        val Off = ServerFacts(Watch.Off, Where.Server(0), null)

        fun of(
            watch: Watch,
            at: Where.Server,
            passes: PassCounter,
        ): ServerFacts =
            when (watch) {
                Watch.Off -> Off
                is Watch.On -> ServerFacts(watch, at, passes)
            }
    }
}

internal inline fun ServerFacts.leveled(
    level: Level,
    make: Disclosure.(Where.Server) -> Fact,
) {
    if (takes(level)) tell(level, make)
}

internal inline fun ServerFacts.debug(make: Disclosure.(Where.Server) -> Fact) {
    if (debug) tell(Level.Debug, make)
}

internal inline fun ServerFacts.info(make: Disclosure.(Where.Server) -> Fact) {
    if (info) tell(Level.Info, make)
}

internal inline fun ServerFacts.warning(make: Disclosure.(Where.Server) -> Fact) {
    if (warning) tell(Level.Warning, make)
}

internal inline fun ServerFacts.told(make: Disclosure.(Where.Server) -> Fact) {
    if (any) tell(Level.Problem, make)
}

/** A path as a fact names it: its family, its port and a short tag of its address, never the address. */
internal fun PathKey.label(): PathLabel = pathLabel(family, port, hi, lo)

/** A path as a fact names it, from the parts of its address. */
internal fun pathLabel(
    family: Int,
    port: Int,
    hi: Long,
    lo: Long,
): PathLabel = PathLabel(family, port, tagOf(hi, lo))

private fun tagOf(
    hi: Long,
    lo: Long,
): Int {
    var h = hi * -0x61c8864680b583ebL + lo
    h = h xor (h ushr 29)
    h *= -0x4b47d1e3e2e3f3d5L
    h = h xor (h ushr 32)
    return (h and 0xFFFF).toInt()
}
