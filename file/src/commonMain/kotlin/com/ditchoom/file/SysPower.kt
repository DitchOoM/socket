package com.ditchoom.file

import com.ditchoom.buffer.bytes
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure

/**
 * The power of a Linux machine, from the directory the kernel lists its supplies in ([dir], `/sys/class/power_supply`, see
 * `Documentation/ABI/testing/sysfs-class-power`). A mouse or a headset has a battery too, and says that its scope is `Device`. Of several batteries the
 * fullest counts: the machine runs as long as one does.
 */
internal class SysPower(
    private val files: FileSystem,
    private val dir: FilePath = FilePath.of("/sys/class/power_supply").fold({ it }, { FilePath.Root }),
) : PowerSource {
    override suspend fun read(): Power {
        val supplies = ArrayList<FilePath>()
        val listed = files.listEach(dir) { path, _ -> supplies += path }.fold({ true }, { false })
        if (!listed) return Power.Unknown
        val batteries = supplies.filter { of(it, "type") == "Battery" && of(it, "scope") != "Device" && of(it, "present") != "0" }
        val states = batteries.map { battery(it) }
        return when {
            states.isEmpty() -> Power.NoBattery
            Power.BatteryNotLow in states -> Power.BatteryNotLow
            Power.Unknown in states -> Power.Unknown
            else -> Power.BatteryLow
        }
    }

    /** Some batteries give a percentage and some only a word. */
    private suspend fun battery(supply: FilePath): Power {
        val percent = of(supply, "capacity").toIntOrNull() ?: UNTOLD
        if (percent != UNTOLD) return Power.ofBattery(percent)
        return when (of(supply, "capacity_level")) {
            "Critical", "Low" -> Power.BatteryLow
            "Normal", "High", "Full" -> Power.BatteryNotLow
            else -> Power.Unknown
        }
    }

    /** What the file [name] of [supply] says, or nothing when there is no such file. */
    private suspend fun of(
        supply: FilePath,
        name: String,
    ): String {
        val path = supply.resolve(name).fold({ it }, { return "" })
        val said = text(path)
        return if (said is String) said.trim() else ""
    }

    private suspend fun text(path: FilePath): Any =
        files.read(path) { read(FilePosition.Start, LONGEST.bytes) { readString(remaining) } }.fold({ it }, { it: Failure -> it })

    private companion object {
        const val UNTOLD = -1
        const val LONGEST = 64
    }
}
