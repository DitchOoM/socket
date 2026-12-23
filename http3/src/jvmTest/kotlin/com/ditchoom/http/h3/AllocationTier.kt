package com.ditchoom.http.h3

import java.lang.management.ManagementFactory

/**
 * Whether this JVM compiles with C1 only (`jvmAllocationC1Test`: `-XX:TieredStopAtLevel=1`). C1 does no escape analysis, so the frames and views
 * that C2 removes are allocated: a pin has its own figure for each tier, as the HTTP/2 and lane pins do.
 */
internal val onlyC1: Boolean = ManagementFactory.getRuntimeMXBean().inputArguments.any { it == "-XX:TieredStopAtLevel=1" }
