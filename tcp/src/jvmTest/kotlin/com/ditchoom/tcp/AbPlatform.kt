package com.ditchoom.tcp

import java.lang.management.ManagementFactory

internal actual fun abEnv(name: String): String? = System.getenv(name)

internal actual fun abProcessCpuNanos(): Long =
    (ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean).processCpuTime
