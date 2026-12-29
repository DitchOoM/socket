@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.Dial
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.putCode
import com.ditchoom.http.tell
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Foreign
import com.ditchoom.sansio.Layer
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.group
import com.ditchoom.sansio.put

/**
 * What an HTTP/3 connection's UDP tunnels tell the observer of its config: which was opened, refused and ended, why, and what became of its
 * datagrams. A tunnel is told at its request stream. A target is the client's own business, so it prints only where the disclosure shows
 * everything; what a tunnel carries never appears.
 */
@ExperimentalHttpApi
public sealed interface UdpTunnelObserved : Observed

/** The layer of an HTTP/3 connection's UDP tunnels: `config.observe(UdpTunneling.Info, logger)`. */
@ExperimentalHttpApi
public object UdpTunneling : Layer<UdpTunnelObserved>("UdpTunneling", { it is UdpTunnelObserved })

/** The tunnel [at] to [target] is open: [role] says whether this end asked for it or carries it. */
@ExperimentalHttpApi
@Value
public class UdpTunnelOpened internal constructor(
    override val at: Where.Stream,
    public val role: H3Role,
    public val target: Dial.HostPort,
) : Fact(),
    UdpTunnelObserved {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("role", Shown(role.name))
        out.put("target", Foreign(target.toString()))
    }
}

/** This end, a client, got no tunnel to [target], for [why]. */
@ExperimentalHttpApi
@Value
public class UdpTunnelNotGranted internal constructor(
    override val at: Where.Link,
    public val target: Dial.HostPort,
    public val why: UdpTunnelNotOpened,
) : Fact(),
    UdpTunnelObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("why", Shown(why.toString()))
        out.put("target", Foreign(target.toString()))
    }
}

/** Why this end, a proxy, refused a tunnel. */
@ExperimentalHttpApi
public sealed interface UdpTunnelRefusal {
    /** The client's SETTINGS did not arrive in time. */
    public data object SettingsTooLate : UdpTunnelRefusal

    /** The client takes no HTTP datagrams, which is all this proxy sends in. */
    public data object ClientLacksDatagrams : UdpTunnelRefusal

    /** The request has a field of content, [field], which one that starts the capsule protocol must not have. */
    @Value
    public class WithContent(
        public val field: ContentField,
    ) : UdpTunnelRefusal

    /** The path is not the proxy's. */
    public data object OtherPath : UdpTunnelRefusal

    /** The path names no host and port. */
    public data object BadTarget : UdpTunnelRefusal

    /** [whose] share is [limit] tunnels, and all of them are taken. */
    @Value
    public class TooMany(
        public val whose: UdpTunnelHolder,
        public val limit: Int,
    ) : UdpTunnelRefusal

    /** The app's admission said no. */
    public data object NotAdmitted : UdpTunnelRefusal

    /** The app's admission threw [thrown]. */
    @Value
    public class AdmissionThrew(
        public val thrown: Throwable,
    ) : UdpTunnelRefusal

    /** The target's address is none this proxy sends to. */
    public data object AddressNotAllowed : UdpTunnelRefusal

    /** The target's name has no address, or could not be looked up. */
    public data object NameNotFound : UdpTunnelRefusal

    /** Looking the target up took too long. */
    public data object NameTooSlow : UdpTunnelRefusal

    /** This proxy has no way to the target's address. */
    public data object NoRoute : UdpTunnelRefusal

    /** The proxy has no socket for the tunnel. */
    public data object NoSocket : UdpTunnelRefusal

    /** None of the relay's ports that were tried is free. */
    public data object NoFreePort : UdpTunnelRefusal
}

/** This end, a proxy, refused the tunnel asked for [at], for [why], and answered [answer]: a status, or a reset. */
@ExperimentalHttpApi
@Value
public class UdpTunnelRefusedByUs internal constructor(
    override val at: Where.Stream,
    public val why: UdpTunnelRefusal,
    public val answer: UdpTunnelAnswer,
) : Fact(),
    UdpTunnelObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        when (why) {
            is UdpTunnelRefusal.WithContent -> out.group("why", Shown("WithContent")) { put("field", Shown(why.field.name)) }
            is UdpTunnelRefusal.TooMany ->
                out.group("why", Shown("TooMany")) {
                    put("whose", Shown(why.whose.name))
                    put("limit", why.limit)
                }
            is UdpTunnelRefusal.AdmissionThrew -> out.group("why", Shown("AdmissionThrew")) { put("thrown", why.thrown) }
            else -> out.put("why", Shown(why.toString()))
        }
        when (answer) {
            is UdpTunnelAnswer.Status -> out.put("status", answer.code)
            is UdpTunnelAnswer.Reset -> out.putCode("reset", answer.code)
        }
    }
}

/** How a proxy says no. */
@ExperimentalHttpApi
public sealed interface UdpTunnelAnswer {
    @Value
    public class Status(
        public val code: Int,
    ) : UdpTunnelAnswer

    /** The request was malformed, or not judged: its stream is reset with [code]. */
    @Value
    public class Reset(
        public val code: Long,
    ) : UdpTunnelAnswer
}

/** The tunnel [at] is over, as [end] says, after [counts]. */
@ExperimentalHttpApi
@Value
public class UdpTunnelClosed internal constructor(
    override val at: Where.Stream,
    public val end: End,
    public val counts: UdpTunnelCounts,
) : Fact(),
    UdpTunnelObserved {
    override val level: Level get() = levelOf(end)

    override fun write(out: FactWriter) {
        out.put("end", end)
        counts.write(out)
    }
}

/** How much the [end] of a tunnel matters. */
internal fun levelOf(end: End): Level =
    when (end) {
        is End.WeClosed, End.WeFinished, End.PeerFinished -> Level.Info
        is End.Violated -> Level.Problem
        is End.Lost -> if (end.why == LossKind.IdleTimeout) Level.Info else Level.Warning
        else -> Level.Warning
    }

internal fun UdpTunnelCounts.write(out: FactWriter) {
    out.put("sent", sent)
    out.put("sendsDropped", sendsDropped)
    out.put("sendsTooBig", sendsTooBig)
    out.put("received", received)
    out.put("receivesDropped", receivesDropped)
    out.put("unknownContext", unknownContext)
}

/** Tells what [make] builds about a connection's tunnels; with no observer nothing is built. */
internal inline fun HttpWatch.tellTunnel(crossinline make: Disclosure.(Where.Link) -> Fact) = tell(UdpTunneling, Level.Problem, make)
