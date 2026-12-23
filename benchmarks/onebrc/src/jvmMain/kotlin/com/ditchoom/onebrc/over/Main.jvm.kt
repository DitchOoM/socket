@file:JvmName("Main_jvmKt")

package com.ditchoom.onebrc.over

import java.lang.management.ManagementFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

fun main(args: Array<String>) = compare(args)

private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean

internal actual fun cpuTime(): Duration = os.processCpuTime.nanoseconds

internal actual fun forget(path: String): Unit = error("the JVM has no call that empties the page cache")
