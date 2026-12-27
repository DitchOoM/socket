package com.ditchoom.testkit.walk

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.IpParse
import com.ditchoom.network.NetworkKind
import com.ditchoom.outcome.Value
import kotlin.time.Duration

/**
 * The family a walk target's host names, decided by the literal the operator gave: an IP literal has its [IpFamily], a name
 * has none the probe can state.
 *
 * It is decided here rather than asked of the transport because there is nothing to ask: every
 * platform's QUIC builder resolves the hostname inside itself, so `TransportConfig.nameResolution`
 * and the connect racer reach TCP only (#615). A name therefore has no family the probe can name,
 * and that second case is modelled instead of guessed — filing a name's walk under `v4` would
 * attribute its migrations to a family it may never have been on.
 */
public sealed interface TargetFamily {
    /** How every log line names it; the analyzer groups on exactly this token. */
    public val label: String

    /** An IP literal of [family]. */
    @Value
    public class Literal(
        val family: IpFamily,
    ) : TargetFamily {
        override val label: String =
            when (family) {
                IpFamily.V4 -> "v4"
                IpFamily.V6 -> "v6"
            }
    }

    /** A name, not a literal: whichever family the platform resolver picks at connect time. */
    public data object ResolverChoice : TargetFamily {
        override val label: String = "resolver"
    }

    public companion object {
        /** An IP literal (IPv4 or IPv6, as [IpAddress.parse] reads one) has its family; anything else is a name. */
        public fun of(host: String): TargetFamily =
            when (val parsed = IpAddress.parse(host)) {
                is IpParse.Parsed -> Literal(parsed.address.family)
                is IpParse.Invalid -> ResolverChoice
            }
    }
}

/** One server a walk connects to, and the family its host names. */
@Value
public class WalkTarget(
    val host: String,
    val port: Int,
) {
    public val family: TargetFamily = TargetFamily.of(host)

    /** `host:port`, an IPv6 literal bracketed so its own colons cannot be read as the port separator. */
    public val authority: String
        get() =
            when (family) {
                is TargetFamily.Literal -> if (family.family == IpFamily.V6) "[$host]:$port" else "$host:$port"
                TargetFamily.ResolverChoice -> "$host:$port"
            }

    /** The pair every line naming a target carries. */
    public val line: String get() = "target=$authority family=${family.label}"

    /** The tag one connection's ledger, liveness and verdict lines are reported under. */
    public fun connectionTag(connection: Int): String = "connection=$connection family=${family.label}"
}

/** What a launcher's host argument parsed to. */
public sealed interface WalkTargetsParse {
    @Value
    public class Parsed(
        val targets: WalkTargets,
    ) : WalkTargetsParse

    /** The argument named no host at all; a hand-driven probe refuses to invent one. */
    public data object NoHost : WalkTargetsParse
}

/**
 * One lane of a walk: a target it keeps a connection to for the whole run, concurrently with every
 * other lane, so each family is exercised on every network the device crosses.
 *
 * [label] is the target's family, suffixed `-2`, `-3`, … when two targets share one. Every line the
 * lane logs starts with [token], so an analyzer demultiplexes lanes instead of merging them.
 */
@Value
public class WalkLane(
    val label: String,
    val target: WalkTarget,
    val index: Int,
    val radio: LaneRadio = LaneRadio.Default,
) {
    public val token: String get() = "lane=$label"

    /** [emit] with this lane's [token] in front of every line. */
    public fun log(emit: (String) -> Unit): (String) -> Unit = { emit("$token $it") }

    /** The stem of this lane's [connection]th trace and qlog files: `conn-v6-0003`. */
    public fun fileStem(connection: Int): String = "conn-$label-" + connection.toString().padStart(4, '0')

    /** How long this lane waits before its first connect, so [lanes] lanes send evenly spread across one [interval]. */
    public fun stagger(
        interval: Duration,
        lanes: Int,
    ): Duration = interval * index / lanes

    public companion object {
        /** The token of a line that belongs to the whole run rather than to one lane. */
        public const val RUN_TOKEN: String = "lane=run"
    }
}

/** Which network a lane's connection runs over. */
public sealed interface LaneRadio {
    /** Whatever the OS makes default, migrating with it. */
    public data object Default : LaneRadio

    /** Always [radio], never migrating off it: that radio's own record, beside the default lane's. */
    @Value
    public class Pinned(
        val radio: NetworkKind.Radio,
    ) : LaneRadio
}

/** How a lane label and a launcher argument name a radio. */
public val NetworkKind.Radio.token: String
    get() =
        when (this) {
            NetworkKind.Wifi -> "wifi"
            NetworkKind.Cellular -> "cellular"
        }

/**
 * The targets one walk runs, one [WalkLane] each, all at once: a device on a stable network holds
 * each connection for the whole run, so a single rotating connection would test one family per run.
 *
 * Non-empty by construction: [first] is a field, so a walk with no target cannot be built.
 *
 * A lane never falls back to another family. A probe that retried the other family when a target
 * was unreachable would hide the one thing this exists to measure — a family that does not work on
 * some network — by quietly succeeding on the other. An unreachable target therefore fails its own
 * lane's attempts, is recorded against itself, and that lane backs off and tries again.
 */
@Value
public class WalkTargets(
    val first: WalkTarget,
    val rest: List<WalkTarget> = emptyList(),
    /** Radios to pin a second lane per target to, beside each target's [LaneRadio.Default] lane. */
    val pinned: List<NetworkKind.Radio> = emptyList(),
) {
    public val all: List<WalkTarget> = listOf(first) + rest

    private val defaultLanes: List<WalkLane> =
        all.mapIndexed { index, target ->
            val family = target.family.label
            val earlier = all.take(index).count { it.family.label == family }
            WalkLane(label = if (earlier == 0) family else "$family-${earlier + 1}", target = target, index = index)
        }

    /** Each target's default lane, then one lane per [pinned] radio per target (`v4-cellular`). */
    public val lanes: List<WalkLane> =
        defaultLanes +
            pinned
                .flatMap { radio ->
                    defaultLanes.map { WalkLane("${it.label}-${radio.token}", it.target, it.index, LaneRadio.Pinned(radio)) }
                }.mapIndexed { i, lane -> WalkLane(lane.label, lane.target, defaultLanes.size + i, lane.radio) }

    /** What `START` carries: every target in lane order, each with its family. */
    public val line: String get() = "targets=" + all.joinToString(",") { "${it.authority}/${it.family.label}" }

    /** The run's `LANES` line: each lane's label and target, and how far apart their sends are spread. */
    public fun lanesLine(interval: Duration): String =
        "LANES " + lanes.joinToString(" ") { "${it.label}=${it.target.authority}" } +
            " staggerMs=${(interval / lanes.size).inWholeMilliseconds}"

    override fun toString(): String = line

    public companion object {
        /**
         * Between hosts in a launcher argument. A comma, because an IPv6 literal is made of colons
         * and no hostname or literal may contain a comma.
         */
        public const val SEPARATOR: Char = ','

        public fun parse(
            spec: String,
            port: Int,
        ): WalkTargetsParse {
            val hosts = spec.split(SEPARATOR).map { it.trim() }.filter { it.isNotEmpty() }
            if (hosts.isEmpty()) return WalkTargetsParse.NoHost
            return WalkTargetsParse.Parsed(
                WalkTargets(WalkTarget(hosts.first(), port), hosts.drop(1).map { WalkTarget(it, port) }),
            )
        }

        /**
         * The radios a launcher argument names, comma-separated (`cellular`, `wifi`): each adds a lane
         * per target pinned to that radio. Empty or absent is none.
         */
        public fun radios(spec: String): List<NetworkKind.Radio> =
            spec.split(SEPARATOR).map { it.trim().lowercase() }.filter { it.isNotEmpty() }.map { name ->
                RADIOS.firstOrNull { it.token == name }
                    ?: error("unknown radio '$name' — expected one of ${RADIOS.joinToString { it.token }}")
            }

        private val RADIOS = listOf(NetworkKind.Wifi, NetworkKind.Cellular)
    }
}
