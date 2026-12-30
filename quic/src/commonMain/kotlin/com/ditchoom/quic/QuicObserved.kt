@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Layer
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put
import com.ditchoom.transport.ConnectSummary
import com.ditchoom.transport.ConnectTiming
import com.ditchoom.transport.ConnectionNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.RunsBesideVpn
import com.ditchoom.transport.VpnSeen
import com.ditchoom.transport.put
import kotlin.jvm.JvmInline
import kotlin.time.Duration

/**
 * What a QUIC connection tells the observer of its config, beside socket's own events: a QUIC connection's connect
 * phases, its failure and its end are socket's `PhaseStarted`/`PhaseEnded`, `ConnectFailed` and `Ended`, so an app's
 * `when` names each once for TCP and QUIC.
 */
sealed interface QuicObserved : Observed

/** The layer of a QUIC connection's own facts: `config.observe(Quic.Warning, logger)`. The connect phases and the end are `com.ditchoom.tcp.Tcp`'s. */
object Quic : Layer<QuicObserved>("Quic", { it is QuicObserved })

/** The QUIC connect completed after [timing]; its handshake settled [facts]. */
@Value
class QuicConnected internal constructor(
    val facts: QuicHandshakeFacts,
    override val timing: ConnectTiming,
    override val at: Where,
) : Fact(),
    QuicObserved,
    ConnectSummary {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("timing", timing)
        out.put("alpn", Shown(facts.applicationProtocol.toString()))
        out.put("resumption", Shown(facts.resumption.toString()))
    }
}

/**
 * The factory this connection was given ([factory], as its `toString` names it) holds managed memory, which native code
 * cannot read: the connection works, staging what it sends in `BufferPool.io` runs, and every byte sent from a managed
 * buffer is copied across. Told once per connection, when it is observed. Level [Level.Warning]: it works, and costs a copy
 * a native factory (`BufferPool.io`, the default) does not.
 */
@Value
class ManagedMemoryStaged
    @InternalQuicApi
    constructor(
        val factory: String,
        override val at: Where,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) = out.put("factory", Shown(factory))
    }

/** The connection moved to another path, for [why]. */
@Value
class PathChanged
    @InternalQuicApi
    constructor(
        val why: PathChange,
        override val at: Where,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) = out.put("why", Shown(why.toString()))
    }

/**
 * [RunsBesideVpn] of a QUIC connection: it goes on over [network] while that answers. It moves into the VPN ([PathChanged]) when a path there is better, or
 * when its own answers no more; with `IntoVpn.OnceItAnswers`, as soon as a path there answers. Where it may not move, it stays.
 */
@Value
class QuicBesideVpn
    @InternalQuicApi
    constructor(
        override val network: ConnectionNetwork,
        override val vpn: VpnSeen,
        override val at: Where,
    ) : Fact(),
        QuicObserved,
        RunsBesideVpn {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) {
            out.put("network", Shown(network.toString()))
            out.put("vpn", Shown(vpn.name))
        }
    }

/** A path the connection probed failed, for [why]; the connection stays where it was. */
@Value
class PathFailed
    @InternalQuicApi
    constructor(
        val why: PathFailure,
        override val at: Where,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) = out.put("why", Shown(why.toString()))
    }

/** The peer does not answer on the path that carries, asked for the first time [silentFor] ago ([PeerAnswering.NotSince]): told once for each path that carried in one silence. */
@Value
class PeerNotAnswering
    @InternalQuicApi
    constructor(
        val silentFor: Duration,
        override val at: Where,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) = out.put("silentFor", Shown(silentFor.toString()))
    }

/** The peer answers again, [after] it was first asked without an answer. */
@Value
class PeerAnswersAgain
    @InternalQuicApi
    constructor(
        val after: Duration,
        override val at: Where,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) = out.put("after", Shown(after.toString()))
    }

/**
 * A stream ended with [end], [at] the stream: today the one a handler threw from, `End.Threw` with what it threw; the
 * stream was reset.
 */
@Value
class StreamEnded
    @InternalQuicApi
    constructor(
        val end: End,
        override val at: Where,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = if (end is End.Threw) Level.Problem else Level.Info

        override fun write(out: FactWriter) = out.put("end", end)
    }

/** Why a connection changed path. An open set. */
@JvmInline
value class PathChange private constructor(
    private val code: Int,
) {
    override fun toString(): String =
        when (code) {
            0 -> "NetworkSwitched"
            1 -> "PeerMoved"
            else -> "StandbyLink"
        }

    companion object {
        /** This side's network changed and the connection followed it to a validated path. */
        val NetworkSwitched: PathChange = PathChange(0)

        /** The peer's address changed. */
        val PeerMoved: PathChange = PathChange(1)

        /** The connection moved onto, or off, its standby link. */
        val StandbyLink: PathChange = PathChange(2)
    }
}

/** Why a probed path failed. An open set. */
@JvmInline
value class PathFailure private constructor(
    private val code: Int,
) {
    override fun toString(): String = if (code == 0) "ValidationFailed" else "Abandoned"

    companion object {
        /** Its validation failed: quiche gave up on it or closed it; it may be probed again. */
        val ValidationFailed: PathFailure = PathFailure(0)

        /** The move to it was given up. */
        val Abandoned: PathFailure = PathFailure(1)
    }
}

/** What a connection is called in its facts: a name, or none while it tells nothing. */
@InternalQuicApi
sealed interface QuicName {
    /** Its facts carry [link]. */
    @Value
    class Named(
        val link: Where.Link,
    ) : QuicName

    /** It was built unwatched. */
    data object Unnamed : QuicName
}

/** A connection whose end, path changes and held steps can be told to an observer. */
@InternalQuicApi interface ObservableQuicLink {
    /** The peer's UDP port. */
    val remotePort: Int

    /**
     * The name this connection's facts carry, when it was built under a watch: the connect's or the server's own. A
     * connection built unwatched has none and is named when [observe] is called; what runs on a named one (HTTP/3) joins it by this name.
     */
    val name: QuicName

    /** Its path changes, held steps and end are told to [watch]'s observer as about [at] from now on. */
    fun observe(
        watch: com.ditchoom.sansio.Watch.On,
        at: Where.Link,
        slowStep: com.ditchoom.transport.SlowStep,
    )

    /** Its handler threw [cause] after [received] and [sent] bytes: its end, told now, is [com.ditchoom.outcome.End.Threw]. */
    fun threw(
        cause: Throwable,
        received: Long,
        sent: Long,
    )
}
