package com.ditchoom.socket.benchmark.android

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import java.io.File

/**
 * What the kernel says this process's threads did, read from /proc/self/task: context switches (voluntary = the thread
 * blocked and will need a wake-up; involuntary = it was preempted) and CPU ticks per thread. Threads that exit between two
 * snapshots drop out of the difference, so it undercounts a pool that churns its threads; the stacks compared here keep theirs.
 */
internal class ProcSnapshot private constructor(
    val voluntarySwitches: Long,
    val involuntarySwitches: Long,
    private val ticksByThread: Map<String, Long>,
) {
    val threads: Int get() = ticksByThread.size

    /** Threads that ran at least [minTicks] clock ticks (10 ms each) since [earlier]; a thread new since then counts from zero. */
    fun activeSince(
        earlier: ProcSnapshot,
        minTicks: Long,
    ): Int = ticksByThread.count { (tid, ticks) -> ticks - (earlier.ticksByThread[tid] ?: 0L) >= minTicks }

    companion object {
        fun take(): ProcSnapshot {
            var voluntary = 0L
            var involuntary = 0L
            val ticks = HashMap<String, Long>()
            File("/proc/self/task").listFiles()?.forEach { task ->
                try {
                    for (line in File(task, "status").readLines()) {
                        when {
                            line.startsWith("voluntary_ctxt_switches:") -> voluntary += line.substringAfter(':').trim().toLong()
                            line.startsWith("nonvoluntary_ctxt_switches:") -> involuntary += line.substringAfter(':').trim().toLong()
                        }
                    }
                    // /proc/<tid>/stat: the name sits in parentheses and may hold spaces, so count fields after the last ')'.
                    val stat = File(task, "stat").readText()
                    val fields = stat.substringAfterLast(')').trim().split(' ')
                    // After the name: state is field 0 here; utime and stime are fields 11 and 12 (14th and 15th of the whole line).
                    ticks[task.name] = fields[11].toLong() + fields[12].toLong()
                } catch (_: Exception) {
                    // The thread exited while it was being read.
                }
            }
            return ProcSnapshot(voluntary, involuntary, ticks)
        }
    }
}

/** The phone's battery temperature (the sensor the OS exposes to apps, tenths of a degree) and thermal status, without a permission. */
internal class ThermalProbe(
    private val context: Context,
) {
    fun batteryC(): Double {
        val intent: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        return if (tenths == Int.MIN_VALUE) Double.NaN else tenths / 10.0
    }

    /** PowerManager.THERMAL_STATUS_*: 0 none, 1 light, 2 moderate, 3 severe, up to 6 shutdown. */
    fun status(): Int = context.getSystemService(PowerManager::class.java).currentThermalStatus
}
