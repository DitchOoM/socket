package com.ditchoom.sansio

/**
 * Whether this process runs on a continuous-integration machine: the environment variable `CI` is set and not empty or
 * `false`. Where the platform has no environment (a browser) it is false. Read when a recording of real bytes is written.
 */
internal expect fun runsOnCi(): Boolean

/**
 * Where the code that writes a recording of real bytes runs, as that writer is told: the input of [RealBytesOnCi.Refuse]. [Detected]
 * (the default) reads the environment of the process; [Local] and [Ci] say it, so what a writer does never depends on the machine it
 * is tried on.
 */
@ExperimentalSansIoApi
public sealed interface RunsWhere {
    /** Read the environment: `CI` set and not empty, `false` or `0` means [Ci]. */
    public object Detected : RunsWhere {
        override fun toString(): String = "RunsWhere.Detected"
    }

    /** A developer's machine: a recording of real bytes may be written. */
    public object Local : RunsWhere {
        override fun toString(): String = "RunsWhere.Local"
    }

    /** A continuous-integration machine: a recording of real bytes is refused unless [RealBytesOnCi.Allow] is said. */
    public object Ci : RunsWhere {
        override fun toString(): String = "RunsWhere.Ci"
    }
}

@OptIn(ExperimentalSansIoApi::class)
internal fun RunsWhere.isCi(): Boolean =
    when (this) {
        RunsWhere.Detected -> runsOnCi()
        RunsWhere.Local -> false
        RunsWhere.Ci -> true
    }

/** The value of `CI` as a platform read it: [value] is empty when unset. */
internal fun ciValueMeansCi(value: String): Boolean = value.isNotEmpty() && !value.equals("false", ignoreCase = true) && value != "0"
