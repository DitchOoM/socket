package com.ditchoom.io.testkit.edge

import com.ditchoom.outcome.Value

/** The systems a socket can stand on, as far as their own answers differ. Android answers as [Linux] does, iOS as [MacOs] does. */
enum class HostSystem { Linux, MacOs, Windows }

/**
 * A question every system answers in its own way, and that a protocol meets only at the edge: what a fake that stands for a system must do as that
 * system does. [S] is who has to answer: the [HostSystem]s for what a kernel decides, another enum where something else does.
 *
 * Each edge has one contract row, run against the real system (it still answers so) and against the fake that stands for it (it answers the same).
 */
interface KnownEdge<S : Enum<S>, out A : Any> {
    /** What [system] does, and how that is known. */
    fun on(system: S): Finding<A>
}

/** What a system [does] at an edge, and the [evidence] for it. */
@Value
class Finding<out A : Any>(
    val does: A,
    val evidence: Evidence,
)

/** How a [Finding] is known. */
sealed interface Evidence {
    /** The edge's row ran on the system itself, last on its version [on]. */
    @Value
    class Probed(
        val on: SystemVersion,
    ) : Evidence

    /** No run of ours asks the system; [source] says so. */
    @Value
    class Reported(
        val source: String,
    ) : Evidence
}

/** A system's version, as far as its behaviour is known to change with it. */
@Value
class SystemVersion(
    val major: Int,
    val minor: Int,
) : Comparable<SystemVersion> {
    override fun compareTo(other: SystemVersion): Int = compareValuesBy(this, other, { it.major }, { it.minor })
}
