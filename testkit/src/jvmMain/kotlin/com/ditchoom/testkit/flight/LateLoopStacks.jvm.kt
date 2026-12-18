package com.ditchoom.testkit.flight

import java.lang.management.ManagementFactory

/** Every thread's full stack with the monitors it holds, the lock it waits for and its synchronizers, as `jstack -l` lists. */
internal actual fun threadsWithLocks(): String? =
    try {
        val mx = ManagementFactory.getThreadMXBean()
        val infos = mx.dumpAllThreads(mx.isObjectMonitorUsageSupported, mx.isSynchronizerUsageSupported)
        val text = StringBuilder()
        for (info in infos) {
            text
                .append('"')
                .append(info.threadName)
                .append("\" tid=")
                .append(info.threadId)
                .append(' ')
                .append(info.threadState)
            if (info.lockName != null) text.append(" on ").append(info.lockName)
            if (info.lockOwnerName != null) text.append(" owned by \"").append(info.lockOwnerName).append('"')
            text.append('\n')
            val stack = info.stackTrace
            for ((depth, frame) in stack.withIndex()) {
                text.append("    at ").append(frame).append('\n')
                for (monitor in info.lockedMonitors) {
                    if (monitor.lockedStackDepth == depth) text.append("    - locked ").append(monitor).append('\n')
                }
            }
            if (info.lockedSynchronizers.isNotEmpty()) {
                text.append("    locked synchronizers:\n")
                for (lock in info.lockedSynchronizers) text.append("    - ").append(lock).append('\n')
            }
            text.append('\n')
        }
        text.toString()
    } catch (e: Throwable) {
        if (e is OutOfMemoryError) throw e
        null
    }

internal actual fun ownPid(): Long? = ProcessHandle.current().pid()

/** Load average, processors and the process's CPU time: what says whether the machine was too busy to run a thread. */
internal actual fun machineLoad(): String {
    val os = ManagementFactory.getOperatingSystemMXBean()
    val text = StringBuilder("load average ${os.systemLoadAverage} on ${os.availableProcessors} processors")
    val sun = os as? com.sun.management.OperatingSystemMXBean
    if (sun != null) {
        text.append(
            ", system cpu ${sun.cpuLoad}, process cpu ${sun.processCpuLoad}, process cpu time ${sun.processCpuTime / NANOS_PER_MS} ms",
        )
    }
    return text.toString()
}

private const val NANOS_PER_MS = 1_000_000L
