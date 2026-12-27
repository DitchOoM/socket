package com.ditchoom.trace.net

import com.ditchoom.outcome.Value
import kotlin.time.Duration

/*
 * What a recorded trace says about the network, as plain values this module owns. A network monitor (a separate module)
 * observes the live network in its own types; the `transport-network` module converts both ways, so a trace is written
 * and read without this module depending on any monitor. The shapes mirror the monitor's ladder exactly: the trace
 * line grammar is unchanged.
 */

/** The network as a trace recorded it: nothing known, no network, a link with no route off it, or a routable one. */
public sealed interface TracedNetworkState {
    public data object Unknown : TracedNetworkState

    public data object Offline : TracedNetworkState

    /** A network that is up. */
    public sealed interface Up : TracedNetworkState {
        public val id: TracedNetworkId
    }

    @Value
    public class LinkLocal(
        override val id: TracedNetworkId,
    ) : Up

    @Value
    public class Routable(
        override val id: TracedNetworkId,
        val internet: TracedInternetAccess,
    ) : Up
}

/** Whether the internet was observed to be reachable on a routable network. */
public sealed interface TracedInternetAccess {
    public data object Unobserved : TracedInternetAccess

    public sealed interface Observed : TracedInternetAccess {
        public data object Confirmed : Observed

        public data object Pending : Observed

        public data object Limited : Observed

        @Value
        public class Blocked(
            val reason: TracedBlockReason,
        ) : Observed
    }
}

/** Why the internet was blocked. */
public sealed interface TracedBlockReason {
    public data object CaptivePortal : TracedBlockReason

    public data object Suspended : TracedBlockReason
}

/** The identity of a network, as recorded: nothing, only the kind of link, or the kind and a platform handle. */
public sealed interface TracedNetworkId {
    public data object Unidentified : TracedNetworkId

    @Value
    public class KindOnly(
        val kind: TracedNetworkKind,
    ) : TracedNetworkId

    /** [handle] is the platform's own number for the link, compared for equality and never parsed. */
    @Value
    public class Link(
        val kind: TracedNetworkKind,
        val handle: Long,
    ) : TracedNetworkId
}

/** The kind of link, as recorded. */
public sealed interface TracedNetworkKind {
    public data object Wifi : TracedNetworkKind

    public data object Cellular : TracedNetworkKind

    public data object Ethernet : TracedNetworkKind

    /** A tunnel over the links in [transports], when the platform told. */
    @Value
    public class Vpn(
        val transports: Set<TracedNetworkKind> = emptySet(),
    ) : TracedNetworkKind

    /** A kind with no typed case; [raw] is the platform's label, kept for diagnostics only. */
    @Value
    public class Other(
        val raw: String,
    ) : TracedNetworkKind
}

/** What the recorded monitor could observe, declared once when recording starts. */
@Value
public class TracedCapability(
    val mechanism: TracedMechanism,
    val resolution: TracedResolution,
)

/** How the recorded monitor learned of changes. */
public sealed interface TracedMechanism {
    public data object PlatformSignalled : TracedMechanism

    @Value
    public class Polled(
        val interval: Duration,
    ) : TracedMechanism

    public data object Static : TracedMechanism

    public data object Unknown : TracedMechanism
}

/** How much of the ladder the recorded monitor could see. */
public sealed interface TracedResolution {
    public data object RouteAndInternet : TracedResolution

    public data object RouteOnly : TracedResolution

    public data object LinkOnly : TracedResolution

    public data object Asserted : TracedResolution
}
