package com.ditchoom.sansio

/**
 * Whether this process runs on a continuous-integration machine: the environment variable `CI` is set and not empty or
 * `false`. Where the platform has no environment (a browser) it is false. Read when a recording of real bytes is written.
 */
internal expect fun runsOnCi(): Boolean

/** The value of `CI` as a platform read it: [value] is null when unset. */
internal fun ciValueMeansCi(value: String?): Boolean = !value.isNullOrEmpty() && !value.equals("false", ignoreCase = true) && value != "0"
