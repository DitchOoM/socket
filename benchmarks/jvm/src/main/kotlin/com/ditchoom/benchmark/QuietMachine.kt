package com.ditchoom.benchmark

import java.lang.management.ManagementFactory
import kotlin.system.exitProcess

/** Whether other programs leave this machine to a measurement: at most [quietCores] cores used by processes that are not part of it. */
internal class QuietMachine {
    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    private val cores = os.availableProcessors
    val quietCores = cores * QUIET_SHARE
    private var ours: List<ProcessHandle> = listOf(ProcessHandle.current())
    private var markedAt = 0L
    private var markedCpu = 0L

    /** Ends the program with a reason when, over [LOOK_MS], the machine is not quiet. */
    fun requireQuiet() {
        mark()
        // The look is a length of time: how busy a machine is has no other measure.
        Thread.sleep(LOOK_MS)
        val busy = othersSinceMark()
        if (busy <= quietCores) return
        System.err.println("NOT STARTED: other programs use %.1f of %d cores, at most %.1f is quiet".format(busy, cores, quietCores))
        exitProcess(NOT_QUIET)
    }

    /** [process] belongs to the measurement too. */
    fun watch(process: Process) {
        ours = ours + process.toHandle()
    }

    fun mark() {
        // The JDK answers the load since the previous call.
        os.cpuLoad
        markedCpu = ourCpu()
        markedAt = System.nanoTime()
    }

    /** The cores that programs not ours used on average since [mark]. */
    fun othersSinceMark(): Double {
        val all = os.cpuLoad * cores
        val own = (ourCpu() - markedCpu).toDouble() / (System.nanoTime() - markedAt)
        return maxOf(0.0, all - own)
    }

    private fun ourCpu(): Long =
        ours.sumOf {
            it
                .info()
                .totalCpuDuration()
                .map { d -> d.toNanos() }
                .orElse(0L)
        }

    private companion object {
        const val QUIET_SHARE = 0.1
        const val LOOK_MS = 10_000L
        const val NOT_QUIET = 75
    }
}
