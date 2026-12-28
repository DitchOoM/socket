package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.LossDetected
import com.ditchoom.quic.PathLabel
import com.ditchoom.quic.ProbeTimeout
import com.ditchoom.quic.Quic
import com.ditchoom.quic.QuicName
import com.ditchoom.quic.quiche.version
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
@Confined
internal class ConnFacts private constructor(
    private val watch: Watch,
    val at: Where.Link,
    private val passes: PassCounter,
) {
    /** The lowest level some route takes, as a rank: 0 Debug, 1 Info, 2 Warning, 3 Problem, [NOTHING] none. */
    private val floor: Int = floorOf(watch)

    /** Whether some route takes a [Level.Debug] fact of the layer. */
    val debug: Boolean get() = floor <= DEBUG

    /** Whether some route takes a fact at [Level.Info] or above. */
    val info: Boolean get() = floor <= INFO

    /** Whether some route takes a fact at [Level.Warning] or above. */
    val warning: Boolean get() = floor <= WARNING

    /** Whether some route takes a fact of any level: one whose level depends on its content is built, and each route filters. */
    val any: Boolean get() = floor <= PROBLEM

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
    fun name(): QuicName = if (watch is Watch.On) QuicName.Named(at) else QuicName.Unnamed

    /** Who is inside the connection: only the one that just entered sets it, so no race. */
    @PublishedApi
    internal var inside: Inside = Inside.Caller
        private set

    /** The loop entered the connection: what is made now carries its pass. */
    fun loopEntered() {
        inside = Inside.Loop
    }

    /** A caller entered the connection: what is made now was made elsewhere. */
    fun callerEntered() {
        inside = Inside.Caller
    }

    /** Tells what [make] builds at [level], about this connection: the caller checked its flag. */
    inline fun tell(
        level: Level,
        make: Disclosure.(Where.Link) -> Fact,
    ) {
        when (val on = watch) {
            Watch.Off -> Unit
            is Watch.On ->
                when (inside) {
                    Inside.Loop -> on.tell(Quic, level, passes) { make(at) }
                    Inside.Caller -> on.tell(Quic, level) { make(at) }
                }
        }
    }

    /** Tells a fact made by a thread that is not the loop's (a handler lane): it carries no pass. */
    inline fun tellElsewhere(
        level: Level,
        make: Disclosure.(Where.Link) -> Fact,
    ) {
        when (val on = watch) {
            Watch.Off -> Unit
            is Watch.On -> on.tell(Quic, level) { make(at) }
        }
    }

    /** The stream [id] of this connection, as a fact names it. */
    fun stream(id: Long): Where.Stream = Where.Stream(at, id)

    companion object {
        val Off = ConnFacts(Watch.Off, Where.Link("off"), PassCounter())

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
    private val passes: PassCounter,
) {
    private val floor: Int = floorOf(watch)

    val debug: Boolean get() = floor <= DEBUG

    val info: Boolean get() = floor <= INFO

    val warning: Boolean get() = floor <= WARNING

    val any: Boolean get() = floor <= PROBLEM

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
        when (val on = watch) {
            Watch.Off -> Unit
            is Watch.On -> on.tell(Quic, level, passes) { make(at) }
        }
    }

    /** Tells a fact another thread may make: it carries no pass. */
    inline fun tellElsewhere(
        level: Level,
        make: Disclosure.(Where.Server) -> Fact,
    ) {
        when (val on = watch) {
            Watch.Off -> Unit
            is Watch.On -> on.tell(Quic, level) { make(at) }
        }
    }

    companion object {
        val Off = ServerFacts(Watch.Off, Where.Server(0), PassCounter())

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

internal inline fun ServerFacts.warningElsewhere(make: Disclosure.(Where.Server) -> Fact) {
    if (warning) tellElsewhere(Level.Warning, make)
}

internal inline fun ServerFacts.told(make: Disclosure.(Where.Server) -> Fact) {
    if (any) tell(Level.Problem, make)
}

/** A path as a fact names it: its family, its port and a short tag of its address, never the address. */
internal fun PeerKey.label(): PathLabel = pathLabel(version, port, hi, lo)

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

/** Who is inside a connection. */
internal sealed interface Inside {
    data object Loop : Inside

    data object Caller : Inside
}

private const val DEBUG = 0
private const val INFO = 1
private const val WARNING = 2
private const val PROBLEM = 3
private const val NOTHING = 4

/** The lowest level [watch] takes a fact of the layer at: every level above it is taken too. */
private fun floorOf(watch: Watch): Int =
    when (watch) {
        Watch.Off -> NOTHING
        is Watch.On ->
            when {
                watch.wants(Quic, Level.Debug) -> DEBUG
                watch.wants(Quic, Level.Info) -> INFO
                watch.wants(Quic, Level.Warning) -> WARNING
                watch.wants(Quic, Level.Problem) -> PROBLEM
                else -> NOTHING
            }
    }
