package com.ditchoom.file

import org.junit.Assume.assumeFalse

/** The host's name for its system: Windows has no POSIX modes, owners, groups, access lists or descriptor counts to read. */
internal val onWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")

/** Ends the calling test as skipped, named in the run, where the host is Windows and [why] is what the test needs that it has not. */
internal fun assumeNotWindows(why: String) = assumeFalse("Windows has no $why", onWindows)
